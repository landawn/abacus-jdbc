/*
 * Copyright (c) 2026, Haiyang Li.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collection;
import java.util.GregorianCalendar;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.jdbc.CannotGetJdbcConnectionException;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.LazyEvaluation;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.exception.UncheckedInterruptedException;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.Jdbc.Columns.ColumnOne;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.Propagation;
import com.landawn.abacus.jdbc.SqlTransaction;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.RefreshCache;
import com.landawn.abacus.jdbc.annotation.Transactional;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.ContinuableFuture;
import com.landawn.abacus.util.function.Function;
import com.landawn.abacus.util.u.Optional;

/**
 * Comprehensive unit tests for all Module 8 fixes across {@link DaoUtil}, {@link BatchUpsert},
 * {@link Dao}, {@link CrudDao}, {@link CrudReadOps}, {@link ReadOps}, {@link UpdateOps},
 * {@link JoinTasks}, {@link JoinLoader}, {@link JoinEntityReadOps}, {@link JoinEntityDeleteOps},
 * and their unchecked counterparts.
 */
public class DaoAndJoinReviewFixesTest extends TestBase {

    // --- Helper entities & DAOs ---

    enum SampleEnum {
        A, B
    }

    static final class CustomBigDecimal extends BigDecimal {
        private static final long serialVersionUID = 1L;

        CustomBigDecimal(final String val) {
            super(val);
        }
    }

    static final class CustomAtomicBoolean extends AtomicBoolean {
        private static final long serialVersionUID = 1L;

        CustomAtomicBoolean(final boolean initialValue) {
            super(initialValue);
        }
    }

    static final class CustomScalarId {
        private final String raw;

        CustomScalarId(final String raw) {
            this.raw = raw;
        }

        @Override
        public String toString() {
            return raw;
        }
    }

    public static class SimpleEntity {
        @Id
        private Long id;
        private String name;

        public SimpleEntity() {
        }

        public SimpleEntity(final Long id, final String name) {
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

    @Table("no_id_upsert_item")
    public static class NoIdUpsertItem {
        private String code;
        private String val;

        public NoIdUpsertItem() {
        }

        public NoIdUpsertItem(final String code, final String val) {
            this.code = code;
            this.val = val;
        }

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }

        public String getVal() {
            return val;
        }

        public void setVal(final String val) {
            this.val = val;
        }
    }

    interface SimpleDao extends Dao<SimpleEntity, SimpleDao> {
    }

    interface SimpleUncheckedDao extends UncheckedDao<SimpleEntity, SimpleUncheckedDao> {
    }

    interface SimpleCrudDao extends CrudDao<SimpleEntity, Long, SimpleCrudDao> {
    }

    interface SimpleUncheckedCrudDao extends UncheckedCrudDao<SimpleEntity, Long, SimpleUncheckedCrudDao> {
    }

    interface NoIdUpsertDao extends Dao<NoIdUpsertItem, NoIdUpsertDao> {
    }

    interface StringDao extends Dao<String, StringDao> {
    }

    public record CompKeyRecord(Long tenantId, Long itemId) {
    }

    public static class CompEntity {
        @Id
        private Long tenantId;
        @Id
        private Long itemId;
        private String name;

        public CompEntity() {
        }

        public CompEntity(final Long tenantId, final Long itemId, final String name) {
            this.tenantId = tenantId;
            this.itemId = itemId;
            this.name = name;
        }

        public Long getTenantId() {
            return tenantId;
        }

        public void setTenantId(final Long tenantId) {
            this.tenantId = tenantId;
        }

        public Long getItemId() {
            return itemId;
        }

        public void setItemId(final Long itemId) {
            this.itemId = itemId;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    interface RecordCompositeCrudDao extends CrudDao<CompEntity, CompKeyRecord, RecordCompositeCrudDao> {
        @Override
        default List<CompEntity> batchGet(final Collection<? extends CompKeyRecord> ids, final Collection<String> selectPropNames, final int batchSize)
                throws SQLException {
            // Typed iteration would immediately throw ClassCastException if batchRefresh ever passed Seid instances here.
            for (final CompKeyRecord key : ids) {
                assertNotNull(key);
            }
            throw new AssertionError("batchRefresh must query via list(selectPropNames, condition) rather than batchGet");
        }
    }

    @Table("rev_uri_item")
    public static class UriKeyEntity {
        @Id
        private URI id;
        private String label;

        public UriKeyEntity() {
        }

        public UriKeyEntity(final URI id, final String label) {
            this.id = id;
            this.label = label;
        }

        public URI getId() {
            return id;
        }

        public void setId(final URI id) {
            this.id = id;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    public interface UriKeyCrudDao extends CrudDao<UriKeyEntity, URI, UriKeyCrudDao> {
    }

    public interface RoutingRevParentDao extends CrudDao<RevParent, Long, RoutingRevParentDao>, JoinEntityHelper<RevParent, RoutingRevParentDao> {
        AtomicReference<java.util.function.Supplier<DataSource>> NEXT_DS = new AtomicReference<>();

        @Override
        default DataSource dataSource() {
            final java.util.function.Supplier<DataSource> supplier = NEXT_DS.get();
            if (supplier == null) {
                throw new IllegalStateException("RoutingRevParentDao.NEXT_DS is not configured");
            }
            return supplier.get();
        }

        @Transactional(propagation = Propagation.REQUIRED)
        default int runChildrenCleanupAndFailInRequired(final RevParent parent) throws SQLException {
            deleteJoinEntities(parent, List.of("ones", "twos"));
            throw new IllegalStateException("force rollback in REQUIRED");
        }

        @Transactional(propagation = Propagation.MANDATORY)
        default DataSource readDataSourceInMandatory() {
            return dataSource();
        }

        @Transactional(propagation = Propagation.NOT_SUPPORTED)
        default DataSource readDataSourceInNotSupported() {
            return dataSource();
        }
    }

    public interface RoutingCacheableRevParentDao extends ReadOnlyDao<RevParent, RoutingCacheableRevParentDao> {
        @Override
        default DataSource dataSource() {
            final java.util.function.Supplier<DataSource> supplier = RoutingRevParentDao.NEXT_DS.get();
            if (supplier == null) {
                throw new IllegalStateException("RoutingRevParentDao.NEXT_DS is not configured");
            }
            return supplier.get();
        }

        @CacheResult(enabled = true)
        default int cachedDataSourceIdentity() {
            return System.identityHashCode(dataSource());
        }

        @RefreshCache
        default int refreshCacheDataSourceIdentity() {
            return System.identityHashCode(dataSource());
        }
    }

    @Table("rev_child_one")
    public static class RevChildOne {
        private Long parentId;
        private String label;

        public Long getParentId() {
            return parentId;
        }

        public void setParentId(final Long parentId) {
            this.parentId = parentId;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    @Table("rev_child_two")
    public static class RevChildTwo {
        private Long parentId;
        private String detail;

        public Long getParentId() {
            return parentId;
        }

        public void setParentId(final Long parentId) {
            this.parentId = parentId;
        }

        public String getDetail() {
            return detail;
        }

        public void setDetail(final String detail) {
            this.detail = detail;
        }
    }

    @Table("rev_parent")
    public static class RevParent {
        @Id
        private Long id;
        @JoinedBy("id = parentId")
        private List<RevChildOne> ones;
        @JoinedBy("id = parentId")
        private List<RevChildTwo> twos;

        public RevParent() {
        }

        public RevParent(final Long id) {
            this.id = id;
        }

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public List<RevChildOne> getOnes() {
            return ones;
        }

        public void setOnes(final List<RevChildOne> ones) {
            this.ones = ones;
        }

        public List<RevChildTwo> getTwos() {
            return twos;
        }

        public void setTwos(final List<RevChildTwo> twos) {
            this.twos = twos;
        }
    }

    interface RevParentDao extends Dao<RevParent, RevParentDao>, JoinEntityHelper<RevParent, RevParentDao> {
    }

    interface RevParentUncheckedDao extends UncheckedDao<RevParent, RevParentUncheckedDao>, UncheckedJoinEntityHelper<RevParent, RevParentUncheckedDao> {
    }

    // --- 1. DaoUtil.withPinnedDataSource / pinnedDataSource ---

    @Test
    public void testPinnedDataSourceNestedAndExceptionHygiene() throws Exception {
        final SimpleDao dao1 = mock(SimpleDao.class);
        final SimpleDao dao2 = mock(SimpleDao.class);
        final DataSource ds1 = mock(DataSource.class);
        final DataSource ds2 = mock(DataSource.class);
        final DataSource ds3 = mock(DataSource.class);

        assertNull(DaoUtil.pinnedDataSource(null));
        assertNull(DaoUtil.pinnedDataSource(dao1));

        assertThrows(IllegalArgumentException.class, () -> DaoUtil.withPinnedDataSource(null, ds1, () -> "x"));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.withPinnedDataSource(dao1, null, () -> "x"));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.withPinnedDataSource(dao1, ds1, null));

        final String result = DaoUtil.withPinnedDataSource(dao1, ds1, () -> {
            assertSame(ds1, DaoUtil.pinnedDataSource(dao1));
            assertNull(DaoUtil.pinnedDataSource(dao2));

            return DaoUtil.withPinnedDataSource(dao2, ds2, () -> {
                assertSame(ds1, DaoUtil.pinnedDataSource(dao1));
                assertSame(ds2, DaoUtil.pinnedDataSource(dao2));

                return DaoUtil.withPinnedDataSource(dao1, ds3, () -> {
                    assertSame(ds3, DaoUtil.pinnedDataSource(dao1));
                    assertSame(ds2, DaoUtil.pinnedDataSource(dao2));
                    return "ok";
                });
            });
        });

        assertEquals("ok", result);
        assertNull(DaoUtil.pinnedDataSource(dao1));
        assertNull(DaoUtil.pinnedDataSource(dao2));

        // Exception unwinds and clears the ThreadLocal cleanly.
        assertThrows(SQLException.class, () -> DaoUtil.withPinnedDataSource(dao1, ds1, () -> {
            assertSame(ds1, DaoUtil.pinnedDataSource(dao1));
            throw new SQLException("boom");
        }));
        assertNull(DaoUtil.pinnedDataSource(dao1));

        final Field tlField = DaoUtil.class.getDeclaredField("PINNED_DATA_SOURCE");
        tlField.setAccessible(true);
        assertNull(((ThreadLocal<?>) tlField.get(null)).get());
    }

    // --- 2. DaoUtil.matchHintForBatch single-key diaeresis folding ---

    @Test
    public void testMatchHintForBatchSingleKeyDiaeresisFolding() {
        final Function<Object, Object> singleUmlaut = DaoUtil.matchHintForBatch(List.of("Ü"), false);
        assertEquals(singleUmlaut.apply("Y"), singleUmlaut.apply("Ü"));
        assertEquals(singleUmlaut.apply("y"), singleUmlaut.apply("u"));

        final Function<Object, Object> singleCharUmlaut = DaoUtil.matchHintForBatch(List.of('\u00fc'), false);
        assertEquals(singleCharUmlaut.apply("Y"), singleCharUmlaut.apply("u"));

        final Function<Object, Object> singleDecomposed = DaoUtil.matchHintForBatch(List.of("U\u0308"), false);
        assertEquals(singleDecomposed.apply("Y"), singleDecomposed.apply("U"));

        final Function<Object, Object> plain = DaoUtil.matchHintForBatch(List.of("abc"), false);
        assertNotEquals(plain.apply("Y"), plain.apply("U"));
    }

    // --- 3. DaoUtil.TaskFailures unwrapped primary suppressed & promotion suppressed ---

    @Test
    public void testTaskFailuresIndexesUnwrappedPrimarySuppressedAndPromotionUnwrappedSuppressed() {
        // Case A: primary wrapper's unwrapped failure already suppresses dup; later task reports wrapped dup with cleanup failure.
        final SQLException first = new SQLException("first");
        final SQLException dup = new SQLException("dup");
        first.addSuppressed(dup);
        final IOException dupWrapperCleanup = new IOException("dup-wrapper-cleanup");
        final CompletionException dupCarrier = new CompletionException(dup);
        dupCarrier.addSuppressed(dupWrapperCleanup);

        final List<ContinuableFuture<Void>> caseA = List.of(ContinuableFuture.run(() -> {
            throw new CompletionException(first);
        }, Runnable::run), ContinuableFuture.run(() -> {
            throw dupCarrier;
        }, Runnable::run));

        final SQLException thrownA = assertThrows(SQLException.class, () -> DaoUtil.complete(caseA));
        assertSame(first, thrownA);
        assertEquals(1, first.getSuppressed().length, "dup must not be added a second time under its wrapper");
        assertSame(dup, first.getSuppressed()[0]);
        assertTrue(Arrays.asList(dup.getSuppressed()).contains(dupWrapperCleanup), "cleanup failure on wrapper must transfer to dup");

        // Case B: outranks(next, first) where next (Error inside CompletionException) already suppresses first under another wrapper.
        final SQLException firstB = new SQLException("first-b");
        final IOException primaryCleanup = new IOException("primary-wrapper-cleanup");
        final CompletionException primaryWrapper = new CompletionException(firstB);
        primaryWrapper.addSuppressed(primaryCleanup);

        final AssertionError err = new AssertionError("promoted-error");
        final CompletionException existingFirstWrapper = new CompletionException(firstB);
        err.addSuppressed(existingFirstWrapper);

        final List<ContinuableFuture<Void>> caseB = List.of(ContinuableFuture.run(() -> {
            throw primaryWrapper;
        }, Runnable::run), ContinuableFuture.run(() -> {
            throw new CompletionException(err);
        }, Runnable::run));

        final AssertionError thrownB = assertThrows(AssertionError.class, () -> DaoUtil.complete(caseB));
        assertSame(err, thrownB);
        assertEquals(1, err.getSuppressed().length, "primary wrapper of already-suppressed firstB must not be duplicated");
        assertSame(existingFirstWrapper, err.getSuppressed()[0]);
        assertTrue(Arrays.asList(firstB.getSuppressed()).contains(primaryCleanup), "cleanup failure on discarded primary wrapper must transfer to firstB");
    }

    // --- 4. DaoUtil.mayHaveKeyAliases, isScalarIdWithAccessors, isJoinEntityHelperDeclaringClass, selectedProperty ---

    @Test
    public void testMayHaveKeyAliasesScalarAccessorsDeclaringClassAndSelectedProperty() {
        // Standard exact types -> false
        for (final Class<?> exact : List.of(boolean.class, Boolean.class, byte.class, Byte.class, short.class, Short.class, int.class, Integer.class,
                long.class, Long.class, BigInteger.class, UUID.class, LocalDate.class, AtomicInteger.class, AtomicLong.class, AtomicBoolean.class,
                SampleEnum.class)) {
            assertFalse(DaoUtil.mayHaveKeyAliases(exact), "Expected exact (no aliases) for " + exact);
        }

        // Aliasable / custom / binary / BigDecimal subclass / Enum base / null -> true
        for (final Class<?> aliasable : Arrays.<Class<?>> asList(byte[].class, BigDecimal.class, CustomBigDecimal.class, CustomScalarId.class, Enum.class,
                String.class, OffsetDateTime.class, null)) {
            assertTrue(DaoUtil.mayHaveKeyAliases(aliasable), "Expected aliasable for " + aliasable);
        }

        // isScalarIdWithAccessors recognizes scalar JDBC types that also expose JavaBean accessors (Calendar & AtomicBoolean subclasses)
        assertTrue(DaoUtil.isScalarIdWithAccessors(CustomAtomicBoolean.class));
        assertTrue(DaoUtil.isScalarIdWithAccessors(AtomicBoolean.class));
        assertTrue(DaoUtil.isScalarIdWithAccessors(Calendar.class));
        assertTrue(DaoUtil.isScalarIdWithAccessors(GregorianCalendar.class));
        assertFalse(DaoUtil.isScalarIdWithAccessors(AtomicInteger.class));
        assertFalse(DaoUtil.isScalarIdWithAccessors(AtomicLong.class));
        assertFalse(DaoUtil.isScalarIdWithAccessors(StringBuilder.class));
        assertFalse(DaoUtil.isScalarIdWithAccessors(String.class));
        assertFalse(DaoUtil.isScalarIdWithAccessors(null));

        // isJoinEntityHelperDeclaringClass covers all 11 join helper / ops interfaces
        for (final Class<?> joinClass : List.of(JoinEntityBase.class, JoinEntityReadOps.class, JoinEntityDeleteOps.class, CrudJoinEntityReadOps.class,
                UncheckedJoinEntityReadOps.class, UncheckedJoinEntityDeleteOps.class, UncheckedCrudJoinEntityReadOps.class, JoinEntityHelper.class,
                UncheckedJoinEntityHelper.class, CrudJoinEntityHelper.class, UncheckedCrudJoinEntityHelper.class)) {
            assertTrue(DaoUtil.isJoinEntityHelperDeclaringClass(joinClass), "Expected true for " + joinClass.getSimpleName());
        }
        assertFalse(DaoUtil.isJoinEntityHelperDeclaringClass(Dao.class));
        assertFalse(DaoUtil.isJoinEntityHelperDeclaringClass(CrudDao.class));
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.isJoinEntityHelperDeclaringClass(null));

        // selectedProperty zero-allocation code-point validation
        final BeanInfo bean = ParserUtil.getBeanInfo(SimpleEntity.class);
        assertNotNull(DaoUtil.selectedProperty(bean, "name"));
        assertNotNull(DaoUtil.selectedProperty(bean, "NAME"));
        assertNull(DaoUtil.selectedProperty(bean, null));
        assertNull(DaoUtil.selectedProperty(bean, ""));
        assertNull(DaoUtil.selectedProperty(bean, "  "));
        assertNull(DaoUtil.selectedProperty(bean, "count(*)"));
        assertNull(DaoUtil.selectedProperty(bean, "name + 1"));
        // Supplementary Unicode code point (not an entity property, must not throw or corrupt surrogate pairs)
        assertNull(DaoUtil.selectedProperty(bean, "name\uD83D\uDE00"));
    }

    // --- 5. Null targetEntityClass() handling in columnMapper, ReadOps.foreach, UpdateOps.update ---

    @SuppressWarnings("unchecked")
    @Test
    public void testNullTargetEntityClassInColumnMapperForeachAndUpdate() throws SQLException {
        final SimpleDao checkedDao = mock(SimpleDao.class, CALLS_REAL_METHODS);
        doReturn(null).when(checkedDao).targetEntityClass();

        final SimpleUncheckedDao uncheckedDao = mock(SimpleUncheckedDao.class, CALLS_REAL_METHODS);
        doReturn(null).when(uncheckedDao).targetEntityClass();

        final StringDao nonBeanDao = mock(StringDao.class, CALLS_REAL_METHODS);
        doReturn(String.class).when(nonBeanDao).targetEntityClass();

        // columnMapper falls back to ColumnOne.getObject() for null or non-bean targetEntityClass
        assertSame(ColumnOne.getObject(), DaoUtil.columnMapper(checkedDao, "name"));
        assertSame(ColumnOne.getObject(), DaoUtil.columnMapper(nonBeanDao, "value"));

        // ReadOps & UncheckedReadOps foreach fall back cleanly via DaoUtil.disposableRowConsumer
        final Condition cond = Filters.eq("id", 1L);
        checkedDao.foreach(cond, row -> {
        });
        checkedDao.foreach(List.of("name"), cond, row -> {
        });
        verify(checkedDao).forEach(eq(cond), any(Jdbc.RowConsumer.class));
        verify(checkedDao).forEach(eq(List.of("name")), eq(cond), any(Jdbc.RowConsumer.class));

        uncheckedDao.foreach(cond, row -> {
        });
        uncheckedDao.foreach(List.of("name"), cond, row -> {
        });
        verify(uncheckedDao).forEach(eq(cond), any(Jdbc.RowConsumer.class));
        verify(uncheckedDao).forEach(eq(List.of("name")), eq(cond), any(Jdbc.RowConsumer.class));

        // UpdateOps & UncheckedUpdateOps update(T, Condition) fall back to entity.getClass()
        final SimpleEntity entity = new SimpleEntity(1L, "alice");
        doReturn(1).when(checkedDao).update(eq(entity), anyCollection(), eq(cond));
        doReturn(1).when(uncheckedDao).update(eq(entity), anyCollection(), eq(cond));

        assertEquals(1, checkedDao.update(entity, cond));
        assertEquals(1, uncheckedDao.update(entity, cond));

        final ArgumentCaptor<Collection<String>> checkedProps = ArgumentCaptor.forClass(Collection.class);
        verify(checkedDao).update(eq(entity), checkedProps.capture(), eq(cond));
        assertTrue(checkedProps.getValue().contains("name"));

        final ArgumentCaptor<Collection<String>> uncheckedProps = ArgumentCaptor.forClass(Collection.class);
        verify(uncheckedDao).update(eq(entity), uncheckedProps.capture(), eq(cond));
        assertTrue(uncheckedProps.getValue().contains("name"));
    }

    // --- 6. Dao.upsert DuplicateResultException & stored match value preservation ---

    @Test
    public void testDaoUpsertThrowsDuplicateResultOnMultiRowUpdateAndPreservesStoredMatchValues() throws SQLException {
        // Part 1a: no-ID entity path where update(row, cond) updates > 1 row -> DuplicateResultException
        final NoIdUpsertDao noIdDao = mock(NoIdUpsertDao.class, CALLS_REAL_METHODS);
        doReturn(mock(DataSource.class)).when(noIdDao).dataSource();
        doReturn(NoIdUpsertItem.class).when(noIdDao).targetEntityClass();
        final Condition noIdCond = Filters.eq("code", "A");
        final NoIdUpsertItem existingNoId = new NoIdUpsertItem("A", "old");
        doReturn(Optional.of(existingNoId)).when(noIdDao).findOnlyOne(noIdCond);
        doReturn(2).when(noIdDao).update(any(NoIdUpsertItem.class), eq(noIdCond));

        assertThrows(DuplicateResultException.class, () -> noIdDao.upsert(new NoIdUpsertItem("A", "new"), noIdCond));

        // Part 1b: nullable-ID entity path where existing row has null ID and update(row, cols, cond) updates > 1 row
        final SimpleDao idDao = mock(SimpleDao.class, CALLS_REAL_METHODS);
        doReturn(mock(DataSource.class)).when(idDao).dataSource();
        doReturn(SimpleEntity.class).when(idDao).targetEntityClass();
        final Condition idCond = Filters.eq("name", "dup");
        final SimpleEntity existingNullId = new SimpleEntity(null, "dup");
        doReturn(Optional.of(existingNullId)).when(idDao).findOnlyOne(idCond);
        doReturn(2).when(idDao).update(any(SimpleEntity.class), anyCollection(), eq(idCond));

        assertThrows(DuplicateResultException.class, () -> idDao.upsert(new SimpleEntity(null, "newName"), idCond));

        // Part 2: H2 integration for Dao.upsert(entity, matchPropNames) preserving stored match spelling
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:dao_upsert_preserve_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        try (Connection conn = ds.getConnection()) {
            JdbcUtil.executeUpdate(conn, "CREATE TABLE no_id_upsert_item (code VARCHAR_IGNORECASE(32), val VARCHAR(64))");
            JdbcUtil.executeUpdate(conn, "INSERT INTO no_id_upsert_item VALUES ('ABC', 'old')");

            final NoIdUpsertDao h2Dao = JdbcUtil.createDao(NoIdUpsertDao.class, ds);
            final NoIdUpsertItem updated = h2Dao.upsert(new NoIdUpsertItem("abc", "new"), List.of("code"));
            assertEquals("ABC", updated.getCode(), "stored match column value must be preserved during upsert merge");
            assertEquals("new", updated.getVal());

            final NoIdUpsertItem stored = h2Dao.findOnlyOne(Filters.eq("code", "abc")).orElseThrow();
            assertEquals("ABC", stored.getCode());
            assertEquals("new", stored.getVal());
        }
    }

    // --- 7. BatchUpsert.ValidatedBatchList & DuplicateResultException throws declarations ---

    @Test
    public void testBatchUpsertValidatedBatchListAndDuplicateResultDeclarations() throws Exception {
        final SimpleEntity e1 = new SimpleEntity(1L, "one");
        final SimpleEntity e2 = new SimpleEntity(2L, "two");
        final Set<SimpleEntity> set = new LinkedHashSet<>(List.of(e1, e2));

        final BatchUpsert.ValidatedBatchList<SimpleEntity> snapshot = BatchUpsert.ValidatedBatchList.copyAndValidate(set);
        assertEquals(List.of(e1, e2), snapshot);
        assertTrue(snapshot.isUnmodified());

        // Exact null-element error messages
        final IllegalArgumentException firstNull = assertThrows(IllegalArgumentException.class,
                () -> BatchUpsert.ValidatedBatchList.copyAndValidate(Arrays.asList(null, e1)));
        assertEquals("The first element in the specified collection 'entities' cannot be null", firstNull.getMessage());

        final IllegalArgumentException laterNull = assertThrows(IllegalArgumentException.class,
                () -> BatchUpsert.ValidatedBatchList.copyAndValidate(Arrays.asList(e1, null)));
        assertEquals("An element of 'entities' cannot be null", laterNull.getMessage());

        // Every mutating operation marks the list as modified so BatchUpsert.execute will re-validate it.
        final BatchUpsert.ValidatedBatchList<SimpleEntity> m1 = BatchUpsert.ValidatedBatchList.copyAndValidate(set);
        m1.set(0, e2);
        assertFalse(m1.isUnmodified());

        final BatchUpsert.ValidatedBatchList<SimpleEntity> m2 = BatchUpsert.ValidatedBatchList.copyAndValidate(set);
        m2.add(e1);
        assertFalse(m2.isUnmodified());

        final BatchUpsert.ValidatedBatchList<SimpleEntity> m3 = BatchUpsert.ValidatedBatchList.copyAndValidate(set);
        m3.listIterator();
        assertFalse(m3.isUnmodified());

        final BatchUpsert.ValidatedBatchList<SimpleEntity> m4 = BatchUpsert.ValidatedBatchList.copyAndValidate(set);
        m4.subList(0, 1);
        assertFalse(m4.isUnmodified());

        // All 4 batchUpsert methods on CrudDao & UncheckedCrudDao declare DuplicateResultException.
        for (final Class<?> daoType : List.of(CrudDao.class, UncheckedCrudDao.class)) {
            int batchUpsertCount = 0;
            for (final Method method : daoType.getDeclaredMethods()) {
                if ("batchUpsert".equals(method.getName())) {
                    batchUpsertCount++;
                    assertTrue(Arrays.asList(method.getExceptionTypes()).contains(DuplicateResultException.class),
                            () -> daoType.getSimpleName() + "." + method.getName() + " must declare DuplicateResultException");
                }
            }
            assertEquals(4, batchUpsertCount, daoType.getSimpleName());
        }
    }

    // --- 8. CrudReadOps.batchRefresh composite-ID no heap pollution & single refresh projection ---

    @SuppressWarnings("unchecked")
    @Test
    public void testCrudReadOpsBatchRefreshCompositeIdNoHeapPollutionAndSingleRefreshProjection() throws SQLException {
        final RecordCompositeCrudDao compDao = mock(RecordCompositeCrudDao.class, CALLS_REAL_METHODS);
        doReturn(CompEntity.class).when(compDao).targetEntityClass();

        final CompEntity db1 = new CompEntity(1L, 10L, "fresh1");
        final CompEntity db2 = new CompEntity(1L, 20L, "fresh2");
        doReturn(List.of(db1, db2)).when(compDao).list(anyCollection(), any(Condition.class));

        final CompEntity e1 = new CompEntity(1L, 10L, "stale1");
        final CompEntity e2 = new CompEntity(1L, 20L, "stale2");

        // Must NOT invoke batchGet (which would fail with ClassCastException / AssertionError).
        assertEquals(2, compDao.batchRefresh(List.of(e1, e2), List.of("name"), 10));
        assertEquals("fresh1", e1.getName());
        assertEquals("fresh2", e2.getName());
        verify(compDao, times(1)).list(anyCollection(), any(Condition.class));

        // Single-entity refresh(entity, propNames) must select ONLY canonical requested props (not append id).
        final SimpleCrudDao singleDao = mock(SimpleCrudDao.class, CALLS_REAL_METHODS);
        doReturn(SimpleEntity.class).when(singleDao).targetEntityClass();
        final SimpleEntity target = new SimpleEntity(5L, "old");
        final SimpleEntity row = new SimpleEntity(null, "new");
        doReturn(row).when(singleDao).getOrNull(eq(5L), anyCollection());

        assertTrue(singleDao.refresh(target, List.of("NAME")));
        assertEquals("new", target.getName());
        assertEquals(5L, target.getId());

        final ArgumentCaptor<Collection<String>> selected = ArgumentCaptor.forClass(Collection.class);
        verify(singleDao).getOrNull(eq(5L), selected.capture());
        assertEquals(List.of("name"), List.copyOf(selected.getValue()));
    }

    // --- 9. CrudReadOps / UncheckedCrudReadOps count(ids, batchSize) ---

    @Test
    public void testCrudReadOpsCountWithBatchSizeCheckedAndUnchecked() throws SQLException {
        final SimpleCrudDao checked = mock(SimpleCrudDao.class, CALLS_REAL_METHODS);
        doReturn(SimpleEntity.class).when(checked).targetEntityClass();
        doAnswer(inv -> ((Condition) inv.getArgument(0)).parameters().size()).when(checked).count(any(Condition.class));

        final SimpleUncheckedCrudDao unchecked = mock(SimpleUncheckedCrudDao.class, CALLS_REAL_METHODS);
        doReturn(SimpleEntity.class).when(unchecked).targetEntityClass();
        doAnswer(inv -> ((Condition) inv.getArgument(0)).parameters().size()).when(unchecked).count(any(Condition.class));

        // Non-positive batchSize rejected even when ids is null or empty
        assertThrows(IllegalArgumentException.class, () -> checked.count(List.of(), 0));
        assertThrows(IllegalArgumentException.class, () -> checked.count(null, -1));
        assertThrows(IllegalArgumentException.class, () -> unchecked.count(List.of(), 0));
        assertThrows(IllegalArgumentException.class, () -> unchecked.count(null, -1));

        assertEquals(0, checked.count(List.of(), 2));
        assertEquals(0, unchecked.count(null, 2));
        verify(checked, never()).count(any(Condition.class));
        verify(unchecked, never()).count(any(Condition.class));

        // Deduplicates and chunks by batchSize
        final List<Long> ids = List.of(1L, 2L, 3L, 2L, 4L, 5L);
        assertEquals(5, checked.count(ids, 2));
        verify(checked, times(3)).count(any(Condition.class));

        assertEquals(5, unchecked.count(ids, 2));
        verify(unchecked, times(3)).count(any(Condition.class));
    }

    // --- 10. JoinEntityDeleteOps dataSource pinning in transaction & validation before tx check ---

    @Test
    public void testJoinEntityDeleteOpsPinsDataSourceInTransactionAndValidatesBeforeTxCheck() throws SQLException {
        // Part 1: dynamically routing dataSource() stays pinned across all property deletes in deleteInTransaction
        final JdbcDataSource ds1 = new JdbcDataSource();
        ds1.setURL("jdbc:h2:mem:pin_del_1_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        final JdbcDataSource ds2 = new JdbcDataSource();
        ds2.setURL("jdbc:h2:mem:pin_del_2_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        final RevParentDao routingDao = mock(RevParentDao.class, CALLS_REAL_METHODS);
        doReturn(RevParentDao.class).when(routingDao).targetDaoInterface();
        doReturn(RevParent.class).when(routingDao).targetEntityClass();
        doReturn("rev_parent").when(routingDao).targetTableName();

        final AtomicInteger dsCallCount = new AtomicInteger();
        doAnswer(inv -> dsCallCount.getAndIncrement() % 2 == 0 ? ds1 : ds2).when(routingDao).dataSource();

        final List<DataSource> observedPinned = new ArrayList<>();
        final RevParent parent = new RevParent(1L);
        doAnswer(inv -> {
            observedPinned.add(DaoUtil.pinnedDataSource(routingDao));
            return 2;
        }).when(routingDao).deleteJoinEntities(parent, "ones");
        doAnswer(inv -> {
            observedPinned.add(DaoUtil.pinnedDataSource(routingDao));
            return 3;
        }).when(routingDao).deleteJoinEntities(parent, "twos");

        assertEquals(5, routingDao.deleteJoinEntities(parent, List.of("ones", "twos")));
        assertEquals(List.of(ds1, ds1), observedPinned, "both deletes inside deleteInTransaction must see the same pinned DataSource");
        assertNull(DaoUtil.pinnedDataSource(routingDao), "pin must be cleared after transaction completes");

        // Part 2: Executor overloads validate joinEntityPropNames, null elements, and join keys BEFORE JoinTasks.isInTransaction
        final RevParentDao strictDao = mock(RevParentDao.class, CALLS_REAL_METHODS);
        doReturn(RevParentDao.class).when(strictDao).targetDaoInterface();
        doReturn(RevParent.class).when(strictDao).targetEntityClass();
        doReturn("rev_parent").when(strictDao).targetTableName();
        doAnswer(inv -> {
            throw new AssertionError("dataSource() must not be called before argument/key validation");
        }).when(strictDao).dataSource();

        assertThrows(IllegalArgumentException.class, () -> strictDao.deleteJoinEntities(parent, List.of("unknownProp"), Runnable::run));
        assertThrows(IllegalArgumentException.class, () -> strictDao.deleteJoinEntities(new RevParent(null), List.of("ones"), Runnable::run));
        assertThrows(IllegalArgumentException.class, () -> strictDao.deleteJoinEntities(Arrays.asList(parent, null), List.of("ones"), Runnable::run));
        assertThrows(IllegalArgumentException.class, () -> strictDao.deleteJoinEntities(Arrays.asList(parent, null), List.of(), Runnable::run));
    }

    // --- 11. JoinTasks.load in-transaction sequential fail-fast, SQL translation, & interrupt restoration ---

    @Test
    public void testJoinTasksLoadInTransactionRunsSequentiallyFailFastAndRestoresInterrupt() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:join_tasks_tx_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        final RevParentDao checkedDao = mock(RevParentDao.class, CALLS_REAL_METHODS);
        doReturn(ds).when(checkedDao).dataSource();

        final RevParentUncheckedDao uncheckedDao = mock(RevParentUncheckedDao.class, CALLS_REAL_METHODS);
        doReturn(ds).when(uncheckedDao).dataSource();

        final Executor forbiddenExecutor = cmd -> {
            throw new AssertionError("Executor must not be used when already in a transaction");
        };

        try (SqlTransaction tran = JdbcUtil.beginTransaction(ds)) {
            assertTrue(JdbcUtil.isInTransaction(ds));

            // Fail-fast on checked DAO: 2nd property is never called; SQLException propagates directly.
            final List<String> visitedChecked = new ArrayList<>();
            final SQLException sqlFailure = new SQLException("boom-checked");
            final SQLException thrownChecked = assertThrows(SQLException.class,
                    () -> JoinTasks.load(checkedDao, List.of("ones", "twos"), forbiddenExecutor, prop -> {
                        visitedChecked.add(prop);
                        throw sqlFailure;
                    }));
            assertSame(sqlFailure, thrownChecked);
            assertEquals(List.of("ones"), visitedChecked);

            // Fail-fast on unchecked DAO: Spring CannotGetJdbcConnectionException with SQLException cause translates to UncheckedSQLException.
            final List<String> visitedUnchecked = new ArrayList<>();
            final SQLException springCause = new SQLException("spring-cause");
            final UncheckedSQLException thrownUnchecked = assertThrows(UncheckedSQLException.class,
                    () -> JoinTasks.load(uncheckedDao, List.of("ones", "twos"), forbiddenExecutor, prop -> {
                        visitedUnchecked.add(prop);
                        throw new CannotGetJdbcConnectionException("spring", springCause);
                    }));
            assertSame(springCause, thrownUnchecked.getCause());
            assertEquals(List.of("ones"), visitedUnchecked);

            // Local interruption flag is restored when an action throws UncheckedInterruptedException.
            Thread.interrupted(); // clear before check
            try {
                assertThrows(UncheckedInterruptedException.class, () -> JoinTasks.load(checkedDao, List.of("ones", "twos"), forbiddenExecutor, prop -> {
                    throw new UncheckedInterruptedException(new InterruptedException("local-stop"));
                }));
                assertTrue(Thread.interrupted(), "Caller interrupt flag must be restored after local interruption");
            } finally {
                Thread.interrupted();
            }

            tran.rollbackIfNotCommitted();
        }
    }

    // --- 12. JoinTasks unified wait-interruption tracking ---

    @Test
    public void testJoinTasksUnifiedWaitInterruptionRecordsAtMostOne() throws Exception {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:join_tasks_wait_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        final RevParentDao dao = mock(RevParentDao.class, CALLS_REAL_METHODS);
        doReturn(ds).when(dao).dataSource();

        final ExecutorService pool = Executors.newSingleThreadExecutor();
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final AtomicReference<Thread> callerRef = new AtomicReference<>(Thread.currentThread());

        // Submit 1st task onto worker thread, then reject 2nd task while interrupting the caller so submit()'s
        // future.get() catches InterruptedException while draining the 1st task.
        final AtomicInteger submitCount = new AtomicInteger();
        final Executor rejectingSecond = cmd -> {
            if (submitCount.getAndIncrement() == 0) {
                pool.execute(cmd);
            } else {
                // Ensure the 1st task is actively running, then interrupt caller right before rejecting.
                try {
                    started.await(5, TimeUnit.SECONDS);
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                callerRef.get().interrupt();
                // Release the worker shortly after so the drain finishes cleanly.
                final Thread releaser = new Thread(() -> {
                    try {
                        Thread.sleep(30);
                    } catch (final InterruptedException ignored) {
                        // ignore
                    } finally {
                        release.countDown();
                    }
                });
                releaser.start();
                throw new RejectedExecutionException("second-rejected");
            }
        };

        try {
            final RejectedExecutionException thrown = assertThrows(RejectedExecutionException.class,
                    () -> JoinTasks.load(dao, List.of("ones", "twos"), rejectingSecond, prop -> {
                        started.countDown();
                        try {
                            release.await(5, TimeUnit.SECONDS);
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }));

            assertTrue(Thread.interrupted(), "Caller interrupt status must be restored");
            final long waitInterruptCount = Arrays.stream(thrown.getSuppressed()).filter(InterruptedException.class::isInstance).count();
            assertEquals(1, waitInterruptCount, "At most one wait InterruptedException should be attached");
        } finally {
            Thread.interrupted();
            release.countDown();
            pool.shutdownNow();
        }
    }

    // --- 13. JoinEntityReadOps rejects null elements even when joinEntityPropNames is null/empty ---

    @Test
    public void testJoinEntityReadOpsRejectsNullElementEvenWhenJoinPropNamesEmpty() {
        final RevParentDao checked = mock(RevParentDao.class, CALLS_REAL_METHODS);
        doReturn(RevParentDao.class).when(checked).targetDaoInterface();
        doReturn(RevParent.class).when(checked).targetEntityClass();
        doReturn("rev_parent").when(checked).targetTableName();

        final RevParentUncheckedDao unchecked = mock(RevParentUncheckedDao.class, CALLS_REAL_METHODS);
        doReturn(RevParentUncheckedDao.class).when(unchecked).targetDaoInterface();
        doReturn(RevParent.class).when(unchecked).targetEntityClass();
        doReturn("rev_parent").when(unchecked).targetTableName();

        final List<RevParent> withNull = Arrays.asList(new RevParent(1L), null);

        for (final Collection<String> emptyNames : Arrays.<Collection<String>> asList(null, List.of())) {
            assertThrows(IllegalArgumentException.class, () -> checked.loadJoinEntities(withNull, emptyNames));
            assertThrows(IllegalArgumentException.class, () -> checked.loadJoinEntities(withNull, emptyNames, Runnable::run));
            assertThrows(IllegalArgumentException.class, () -> checked.loadJoinEntitiesIfAbsent(withNull, emptyNames));
            assertThrows(IllegalArgumentException.class, () -> checked.loadJoinEntitiesIfAbsent(withNull, emptyNames, Runnable::run));

            assertThrows(IllegalArgumentException.class, () -> unchecked.loadJoinEntities(withNull, emptyNames));
            assertThrows(IllegalArgumentException.class, () -> unchecked.loadJoinEntities(withNull, emptyNames, Runnable::run));
            assertThrows(IllegalArgumentException.class, () -> unchecked.loadJoinEntitiesIfAbsent(withNull, emptyNames));
            assertThrows(IllegalArgumentException.class, () -> unchecked.loadJoinEntitiesIfAbsent(withNull, emptyNames, Runnable::run));
        }
    }

    // --- 14. JoinLoader checks all requested classes are mapped before checking entity keys ---

    @Test
    public void testJoinLoaderChecksAllClassesMappedBeforeCheckingEntityKeys() {
        final RevParentDao dao = mock(RevParentDao.class, CALLS_REAL_METHODS);
        doReturn(RevParentDao.class).when(dao).targetDaoInterface();
        doReturn(RevParent.class).when(dao).targetEntityClass();
        doReturn("rev_parent").when(dao).targetTableName();

        // Parent has null key (would fail key check for RevChildOne), while 2nd class (String.class) is unmapped.
        final RevParent nullKeyParent = new RevParent(null);
        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> JoinLoader.load(dao, nullKeyParent, List.of(RevChildOne.class, String.class)));
        assertTrue(ex.getMessage().contains("No joined property of type"), ex.getMessage());
    }

    // --- 15. @LazyEvaluation on JoinEntityReadOps.stream(...) & UncheckedJoinEntityDeleteOps hierarchy ---

    @Test
    public void testJoinEntityReadOpsStreamLazyAnnotationAndUncheckedDeleteHierarchy() throws IOException {
        int streamMethodCount = 0;
        for (final Method method : JoinEntityReadOps.class.getDeclaredMethods()) {
            if ("stream".equals(method.getName())) {
                streamMethodCount++;
            }
        }
        assertEquals(3, streamMethodCount);

        // @LazyEvaluation has RetentionPolicy.CLASS, so verify its descriptor is emitted in JoinEntityReadOps.class bytecode.
        final String descriptor = "L" + LazyEvaluation.class.getName().replace('.', '/') + ";";
        try (InputStream in = JoinEntityReadOps.class.getResourceAsStream("JoinEntityReadOps.class")) {
            assertNotNull(in);
            final String bytecode = new String(in.readAllBytes(), StandardCharsets.ISO_8859_1);
            assertTrue(bytecode.contains(descriptor), "JoinEntityReadOps.class must retain @LazyEvaluation descriptor " + descriptor);
        }

        // UncheckedJoinEntityDeleteOps is decoupled from UncheckedJoinEntityReadOps, while UncheckedJoinEntityHelper extends both.
        assertFalse(UncheckedJoinEntityReadOps.class.isAssignableFrom(UncheckedJoinEntityDeleteOps.class));
        assertTrue(UncheckedJoinEntityReadOps.class.isAssignableFrom(UncheckedJoinEntityHelper.class));
        assertTrue(UncheckedJoinEntityDeleteOps.class.isAssignableFrom(UncheckedJoinEntityHelper.class));
    }

    // --- 16. Executor join deletes & loads resolve dataSource() ONCE and stay inside DB A's transaction ---

    @Test
    public void testExecutorJoinDeletesAndLoadsStayPinnedToActiveTransactionDataSource() throws SQLException {
        final JdbcDataSource dsA = new JdbcDataSource();
        dsA.setURL("jdbc:h2:mem:join_route_a_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        final JdbcDataSource dsB = new JdbcDataSource();
        dsB.setURL("jdbc:h2:mem:join_route_b_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        try (Connection connA = dsA.getConnection();
             Connection connB = dsB.getConnection()) {
            for (final Connection c : List.of(connA, connB)) {
                JdbcUtil.executeUpdate(c, "CREATE TABLE rev_parent (id BIGINT PRIMARY KEY)");
                JdbcUtil.executeUpdate(c, "CREATE TABLE rev_child_one (parent_id BIGINT, label VARCHAR(64))");
                JdbcUtil.executeUpdate(c, "CREATE TABLE rev_child_two (parent_id BIGINT, detail VARCHAR(64))");
                JdbcUtil.executeUpdate(c, "INSERT INTO rev_parent VALUES (1)");
                JdbcUtil.executeUpdate(c, "INSERT INTO rev_child_one VALUES (1, 'one')");
                JdbcUtil.executeUpdate(c, "INSERT INTO rev_child_two VALUES (1, 'two')");
            }

            final RoutingRevParentDao dao = JdbcUtil.createDao(RoutingRevParentDao.class, dsA);
            final Executor forbiddenExecutor = cmd -> {
                throw new AssertionError("Executor must not be used inside an active transaction");
            };

            try {
                // Multi-prop entity delete with Executor: 1st dataSource() call returns dsA (in tx),
                // subsequent calls would return dsB if not resolved once & pinned.
                final AtomicInteger routeCalls = new AtomicInteger();
                RoutingRevParentDao.NEXT_DS.set(() -> routeCalls.getAndIncrement() == 0 ? dsA : dsB);
                try (SqlTransaction txA = JdbcUtil.beginTransaction(dsA)) {
                    final RevParent p = new RevParent(1L);
                    assertEquals(2, dao.deleteJoinEntities(p, List.of("ones", "twos"), forbiddenExecutor));
                    assertEquals(1, routeCalls.get(), "dataSource() must be resolved only once");
                    txA.rollback();
                }
                assertEquals(1, JdbcUtil.prepareQuery(connA, "SELECT COUNT(*) FROM rev_child_one").queryForInt().orElseZero(),
                        "rolling back DB A must undo DB A's deletes");
                assertEquals(1, JdbcUtil.prepareQuery(connA, "SELECT COUNT(*) FROM rev_child_two").queryForInt().orElseZero());
                assertEquals(1, JdbcUtil.prepareQuery(connB, "SELECT COUNT(*) FROM rev_child_one").queryForInt().orElseZero(), "DB B must remain untouched");
                assertEquals(1, JdbcUtil.prepareQuery(connB, "SELECT COUNT(*) FROM rev_child_two").queryForInt().orElseZero());

                // Single-prop entity delete with Executor must also pin dsA.
                routeCalls.set(0);
                try (SqlTransaction txA = JdbcUtil.beginTransaction(dsA)) {
                    assertEquals(1, dao.deleteJoinEntities(new RevParent(1L), List.of("ones"), forbiddenExecutor));
                    assertEquals(1, routeCalls.get());
                    txA.rollback();
                }
                assertEquals(1, JdbcUtil.prepareQuery(connA, "SELECT COUNT(*) FROM rev_child_one").queryForInt().orElseZero());
                assertEquals(1, JdbcUtil.prepareQuery(connB, "SELECT COUNT(*) FROM rev_child_one").queryForInt().orElseZero());

                // Collection multi-prop delete with Executor must also stay pinned to dsA.
                routeCalls.set(0);
                try (SqlTransaction txA = JdbcUtil.beginTransaction(dsA)) {
                    assertEquals(2, dao.deleteJoinEntities(List.of(new RevParent(1L)), List.of("ones", "twos"), forbiddenExecutor));
                    assertEquals(1, routeCalls.get());
                    txA.rollback();
                }
                assertEquals(1, JdbcUtil.prepareQuery(connA, "SELECT COUNT(*) FROM rev_child_one").queryForInt().orElseZero());
                assertEquals(1, JdbcUtil.prepareQuery(connA, "SELECT COUNT(*) FROM rev_child_two").queryForInt().orElseZero());
                assertEquals(1, JdbcUtil.prepareQuery(connB, "SELECT COUNT(*) FROM rev_child_one").queryForInt().orElseZero());
                assertEquals(1, JdbcUtil.prepareQuery(connB, "SELECT COUNT(*) FROM rev_child_two").queryForInt().orElseZero());

                // JoinTasks.load with Executor inside DB A's transaction must also pin dsA and see uncommitted writes.
                routeCalls.set(0);
                try (SqlTransaction txA = JdbcUtil.beginTransaction(dsA)) {
                    JdbcUtil.executeUpdate(dsA, "INSERT INTO rev_child_one VALUES (1, 'uncommitted-A')");
                    final RevParent p = new RevParent(1L);
                    dao.loadJoinEntities(p, List.of("ones", "twos"), forbiddenExecutor);
                    assertEquals(1, routeCalls.get());
                    assertEquals(2, p.getOnes().size(), "must read uncommitted rows from DB A instead of routing to DB B");
                    assertEquals(1, p.getTwos().size());
                    txA.rollback();
                }
            } finally {
                RoutingRevParentDao.NEXT_DS.set(null);
            }
        }
    }

    // --- 17. batchRefresh refreshes all case-insensitive URI aliases regardless of batchSize ---

    @Test
    public void testBatchRefreshUriIdsConsistentAcrossBatchSizes() throws SQLException {
        assertTrue(DaoUtil.mayMatchOutsideHint(URI.class));
        assertTrue(DaoUtil.mayMatchOutsideHint(byte[].class));
        assertTrue(DaoUtil.mayMatchOutsideHint(CustomBigDecimal.class));
        assertTrue(DaoUtil.mayMatchOutsideHint(Enum.class));
        assertTrue(DaoUtil.mayMatchOutsideHint(null));
        assertFalse(DaoUtil.mayMatchOutsideHint(BigDecimal.class));
        assertFalse(DaoUtil.mayMatchOutsideHint(float.class));
        assertFalse(DaoUtil.mayMatchOutsideHint(Float.class));
        assertFalse(DaoUtil.mayMatchOutsideHint(double.class));
        assertFalse(DaoUtil.mayMatchOutsideHint(Double.class));

        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:uri_refresh_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        try (Connection conn = ds.getConnection()) {
            JdbcUtil.executeUpdate(conn, "CREATE TABLE rev_uri_item (id VARCHAR_IGNORECASE(64) PRIMARY KEY, label VARCHAR(64))");
            JdbcUtil.executeUpdate(conn, "INSERT INTO rev_uri_item (id, label) VALUES ('/Foo', 'fresh')");

            final UriKeyCrudDao dao = JdbcUtil.createDao(UriKeyCrudDao.class, ds);

            for (final int batchSize : new int[] { 1, 2 }) {
                final UriKeyEntity upper = new UriKeyEntity(URI.create("/Foo"), "stale-upper");
                final UriKeyEntity lower = new UriKeyEntity(URI.create("/foo"), "stale-lower");

                final int refreshed = dao.batchRefresh(List.of(upper, lower), List.of("label"), batchSize);
                assertEquals(2, refreshed, "batchSize=" + batchSize + " must refresh both /Foo and /foo");
                assertEquals("fresh", upper.getLabel());
                assertEquals("fresh", lower.getLabel());
            }
        }
    }

    // --- 18. Routed join/transactional/cached ops stay pinned to DB A when DAO cache scope or @Transactional is active ---

    @Test
    public void testRoutedJoinAndTransactionalOpsStayPinnedWithActiveDaoCacheScope() throws SQLException {
        final JdbcDataSource dsA = new JdbcDataSource();
        dsA.setURL("jdbc:h2:mem:join_cache_route_a_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        final JdbcDataSource dsB = new JdbcDataSource();
        dsB.setURL("jdbc:h2:mem:join_cache_route_b_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        try (Connection connA = dsA.getConnection();
             Connection connB = dsB.getConnection()) {
            for (final Connection c : List.of(connA, connB)) {
                JdbcUtil.executeUpdate(c, "CREATE TABLE rev_parent (id BIGINT PRIMARY KEY)");
                JdbcUtil.executeUpdate(c, "CREATE TABLE rev_child_one (parent_id BIGINT, label VARCHAR(64))");
                JdbcUtil.executeUpdate(c, "CREATE TABLE rev_child_two (parent_id BIGINT, detail VARCHAR(64))");
                JdbcUtil.executeUpdate(c, "INSERT INTO rev_parent VALUES (1)");
                JdbcUtil.executeUpdate(c, "INSERT INTO rev_child_one VALUES (1, 'one')");
                JdbcUtil.executeUpdate(c, "INSERT INTO rev_child_two VALUES (1, 'two')");
            }

            final RoutingRevParentDao dao = JdbcUtil.createDao(RoutingRevParentDao.class, dsA);
            final RoutingCacheableRevParentDao cacheableDao = JdbcUtil.createDao(RoutingCacheableRevParentDao.class, dsA,
                    JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
            final Executor forbiddenExecutor = cmd -> {
                throw new AssertionError("Executor must not be used inside an active transaction");
            };

            try {
                final AtomicInteger routeCalls = new AtomicInteger();
                RoutingRevParentDao.NEXT_DS.set(() -> routeCalls.getAndIncrement() == 0 ? dsA : dsB);

                // 1) Active openDaoCacheScope() + executor join delete inside DB A's transaction:
                // DaoImpl cache wrapper resolves dsA once and must pin it so JoinTasks does not route to dsB.
                try (JdbcUtil.DaoCacheScope ignoredCache = JdbcUtil.openDaoCacheScope();
                     SqlTransaction txA = JdbcUtil.beginTransaction(dsA)) {
                    final RevParent p = new RevParent(1L);
                    assertEquals(2, dao.deleteJoinEntities(p, List.of("ones", "twos"), forbiddenExecutor));
                    assertEquals(1, routeCalls.get(), "dataSource() must be resolved once even with openDaoCacheScope()");
                    txA.rollback();
                }
                assertEquals(1, JdbcUtil.prepareQuery(connA, "SELECT COUNT(*) FROM rev_child_one").queryForInt().orElseZero());
                assertEquals(1, JdbcUtil.prepareQuery(connA, "SELECT COUNT(*) FROM rev_child_two").queryForInt().orElseZero());
                assertEquals(1, JdbcUtil.prepareQuery(connB, "SELECT COUNT(*) FROM rev_child_one").queryForInt().orElseZero(),
                        "rolling back DB A must leave DB B untouched");
                assertEquals(1, JdbcUtil.prepareQuery(connB, "SELECT COUNT(*) FROM rev_child_two").queryForInt().orElseZero(),
                        "rolling back DB A must leave DB B untouched");

                // 2) Active openDaoCacheScope() + executor join load inside DB A's transaction:
                // must see uncommitted writes in DB A rather than escaping to DB B.
                routeCalls.set(0);
                try (JdbcUtil.DaoCacheScope ignoredCache = JdbcUtil.openDaoCacheScope();
                     SqlTransaction txA = JdbcUtil.beginTransaction(dsA)) {
                    JdbcUtil.executeUpdate(dsA, "INSERT INTO rev_child_one VALUES (1, 'uncommitted-A')");
                    JdbcUtil.executeUpdate(dsA, "INSERT INTO rev_child_two VALUES (1, 'uncommitted-A-2')");
                    final RevParent p = new RevParent(1L);
                    dao.loadJoinEntities(p, List.of("ones", "twos"), forbiddenExecutor);
                    assertEquals(1, routeCalls.get());
                    assertEquals(2, p.getOnes().size(), "join read with active cache scope must see uncommitted rows in DB A");
                    assertEquals(2, p.getTwos().size(), "join read with active cache scope must see uncommitted rows in DB A");
                    txA.rollback();
                }

                // 3) Sequential multi-prop join load (both without and with openDaoCacheScope()) must resolve dataSource() once
                // and read uncommitted writes for ALL properties from DB A.
                for (final boolean withCacheScope : new boolean[] { false, true }) {
                    routeCalls.set(0);
                    try (JdbcUtil.DaoCacheScope ignoredCache = withCacheScope ? JdbcUtil.openDaoCacheScope() : null;
                         SqlTransaction txA = JdbcUtil.beginTransaction(dsA)) {
                        JdbcUtil.executeUpdate(dsA, "INSERT INTO rev_child_one VALUES (1, 'seq-A-1')");
                        JdbcUtil.executeUpdate(dsA, "INSERT INTO rev_child_two VALUES (1, 'seq-A-2')");
                        final RevParent p = new RevParent(1L);
                        dao.loadJoinEntities(p, List.of("ones", "twos"));
                        assertEquals(1, routeCalls.get(), "sequential multi-prop load must resolve dataSource() once (cacheScope=" + withCacheScope + ")");
                        assertEquals(2, p.getOnes().size());
                        assertEquals(2, p.getTwos().size());
                        txA.rollback();
                    }
                }

                // 4) @RefreshCache and @CacheResult(enabled = true) on a Cacheable DAO pin the resolved DataSource across the body.
                routeCalls.set(0);
                try (SqlTransaction txA = JdbcUtil.beginTransaction(dsA)) {
                    assertEquals(System.identityHashCode(dsA), cacheableDao.refreshCacheDataSourceIdentity());
                    assertEquals(1, routeCalls.get(), "@RefreshCache must pin its resolved DataSource");
                    txA.rollback();
                }

                routeCalls.set(0);
                assertEquals(System.identityHashCode(dsA), cacheableDao.cachedDataSourceIdentity());
                assertEquals(1, routeCalls.get(), "@CacheResult must pin its resolved DataSource");

                // 5) @Transactional(REQUIRED / MANDATORY / NOT_SUPPORTED) pins the resolved DataSource across its body.
                routeCalls.set(0);
                assertThrows(IllegalStateException.class, () -> dao.runChildrenCleanupAndFailInRequired(new RevParent(1L)));
                assertEquals(1, routeCalls.get(), "@Transactional(REQUIRED) must pin its resolved DataSource");
                assertEquals(1, JdbcUtil.prepareQuery(connA, "SELECT COUNT(*) FROM rev_child_one").queryForInt().orElseZero());
                assertEquals(1, JdbcUtil.prepareQuery(connB, "SELECT COUNT(*) FROM rev_child_one").queryForInt().orElseZero(),
                        "rolling back REQUIRED on DB A must leave DB B untouched");

                routeCalls.set(0);
                try (SqlTransaction txA = JdbcUtil.beginTransaction(dsA)) {
                    assertSame(dsA, dao.readDataSourceInMandatory());
                    assertEquals(1, routeCalls.get());
                    routeCalls.set(0);
                    assertSame(dsA, dao.readDataSourceInNotSupported());
                    assertEquals(1, routeCalls.get());
                    txA.rollback();
                }
            } finally {
                RoutingRevParentDao.NEXT_DS.set(null);
            }
        }
    }
}
