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
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.ArgumentMatchers.same;
import static org.mockito.Mockito.CALLS_REAL_METHODS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doNothing;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.withSettings;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collection;
import java.util.Collections;
import java.util.Comparator;
import java.util.GregorianCalendar;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.ListIterator;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.LockSupport;
import java.util.function.Consumer;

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
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.util.ContinuableFuture;
import com.landawn.abacus.util.function.Function;
import com.landawn.abacus.util.stream.Stream;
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

    public interface SimpleCrudDao extends CrudDao<SimpleEntity, Long, SimpleCrudDao> {
    }

    public interface SimpleUncheckedCrudDao extends UncheckedCrudDao<SimpleEntity, Long, SimpleUncheckedCrudDao> {
    }

    public interface NoIdUpsertDao extends Dao<NoIdUpsertItem, NoIdUpsertDao> {
    }

    public interface NoIdUncheckedUpsertDao extends UncheckedDao<NoIdUpsertItem, NoIdUncheckedUpsertDao> {
    }

    interface NoIdCrudDao extends CrudDao<NoIdUpsertItem, String, NoIdCrudDao> {
    }

    interface NoIdUncheckedCrudDao extends UncheckedCrudDao<NoIdUpsertItem, String, NoIdUncheckedCrudDao> {
    }

    interface StringDao extends Dao<String, StringDao> {
    }

    interface UncheckedStringDao extends UncheckedDao<String, UncheckedStringDao> {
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

    interface UncheckedRecordCompositeCrudDao extends UncheckedCrudDao<CompEntity, CompKeyRecord, UncheckedRecordCompositeCrudDao> {
        @Override
        default List<CompEntity> batchGet(final Collection<? extends CompKeyRecord> ids, final Collection<String> selectPropNames, final int batchSize) {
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

    interface UncheckedJoinOnly extends UncheckedJoinEntityHelper<RevParent, RevParentUncheckedDao> {
    }

    interface CheckedReadOnlyRevParentDao extends ReadOnlyDao<RevParent, CheckedReadOnlyRevParentDao> {
    }

    @Table("rev_twin_child")
    public static class RevTwinChild {
        private Long primaryParentId;
        private Long secondaryParentId;
        private String tag;

        public Long getPrimaryParentId() {
            return primaryParentId;
        }

        public void setPrimaryParentId(final Long primaryParentId) {
            this.primaryParentId = primaryParentId;
        }

        public Long getSecondaryParentId() {
            return secondaryParentId;
        }

        public void setSecondaryParentId(final Long secondaryParentId) {
            this.secondaryParentId = secondaryParentId;
        }

        public String getTag() {
            return tag;
        }

        public void setTag(final String tag) {
            this.tag = tag;
        }
    }

    @Table("rev_twin_parent")
    public static class RevTwinParent {
        @Id
        private Long id;
        @JoinedBy("id = primaryParentId")
        private List<RevTwinChild> primaryChildren;
        @JoinedBy("id = secondaryParentId")
        private List<RevTwinChild> secondaryChildren;

        public RevTwinParent() {
        }

        public RevTwinParent(final Long id) {
            this.id = id;
        }

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public List<RevTwinChild> getPrimaryChildren() {
            return primaryChildren;
        }

        public void setPrimaryChildren(final List<RevTwinChild> primaryChildren) {
            this.primaryChildren = primaryChildren;
        }

        public List<RevTwinChild> getSecondaryChildren() {
            return secondaryChildren;
        }

        public void setSecondaryChildren(final List<RevTwinChild> secondaryChildren) {
            this.secondaryChildren = secondaryChildren;
        }
    }

    public interface RoutingCrudRevParentDao
            extends CrudDao<RevParent, Long, RoutingCrudRevParentDao>, CrudJoinEntityHelper<RevParent, Long, RoutingCrudRevParentDao> {
        @Override
        default DataSource dataSource() {
            final java.util.function.Supplier<DataSource> supplier = RoutingRevParentDao.NEXT_DS.get();
            if (supplier == null) {
                throw new IllegalStateException("RoutingRevParentDao.NEXT_DS is not configured");
            }
            return supplier.get();
        }
    }

    public interface CapturingRoutingRevParentDao extends RoutingCrudRevParentDao {
        @Override
        default Stream<RevParent> stream(final Collection<String> selectPropNames, final Condition cond) {
            // Capture the target immediately, while leaving the actual SELECT lazy.
            return JdbcUtil.createDao(RevParentDao.class, dataSource()).stream(selectPropNames, cond);
        }
    }

    public interface PagedRoutingRevParentDao extends RoutingCrudRevParentDao {
        @Override
        default Stream<RevParent> stream(final Collection<String> selectPropNames, final Condition cond) {
            return Stream.of(0, JdbcUtil.DEFAULT_BATCH_SIZE).flatmap(offset -> {
                try {
                    return list(selectPropNames, Criteria.builder().where(cond).orderBy("id").limit(JdbcUtil.DEFAULT_BATCH_SIZE, offset).build());
                } catch (final SQLException e) {
                    throw new UncheckedSQLException(e);
                }
            });
        }
    }

    public interface RoutingUncheckedCrudRevParentDao extends UncheckedCrudDao<RevParent, Long, RoutingUncheckedCrudRevParentDao>,
            UncheckedCrudJoinEntityHelper<RevParent, Long, RoutingUncheckedCrudRevParentDao> {
        @Override
        default DataSource dataSource() {
            final java.util.function.Supplier<DataSource> supplier = RoutingRevParentDao.NEXT_DS.get();
            if (supplier == null) {
                throw new IllegalStateException("RoutingRevParentDao.NEXT_DS is not configured");
            }
            return supplier.get();
        }
    }

    public interface RoutingTwinParentDao
            extends CrudDao<RevTwinParent, Long, RoutingTwinParentDao>, CrudJoinEntityHelper<RevTwinParent, Long, RoutingTwinParentDao> {
        @Override
        default DataSource dataSource() {
            final java.util.function.Supplier<DataSource> supplier = RoutingRevParentDao.NEXT_DS.get();
            if (supplier == null) {
                throw new IllegalStateException("RoutingRevParentDao.NEXT_DS is not configured");
            }
            return supplier.get();
        }
    }

    public interface RoutingUncheckedTwinParentDao extends UncheckedCrudDao<RevTwinParent, Long, RoutingUncheckedTwinParentDao>,
            UncheckedCrudJoinEntityHelper<RevTwinParent, Long, RoutingUncheckedTwinParentDao> {
        @Override
        default DataSource dataSource() {
            final java.util.function.Supplier<DataSource> supplier = RoutingRevParentDao.NEXT_DS.get();
            if (supplier == null) {
                throw new IllegalStateException("RoutingRevParentDao.NEXT_DS is not configured");
            }
            return supplier.get();
        }
    }

    @SuppressWarnings("unchecked")
    private static <E extends Throwable> RuntimeException sneakyThrow(final Throwable failure) throws E {
        throw (E) failure;
    }

    private static boolean awaitCondition(final java.util.function.BooleanSupplier condition, final long timeoutMillis) {
        final long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMillis);
        while (!condition.getAsBoolean()) {
            if (System.nanoTime() >= deadline) {
                return false;
            }
            LockSupport.parkNanos(TimeUnit.MILLISECONDS.toNanos(1));
        }
        return true;
    }

    private static boolean isWaitingInCloseAndAwait(final Thread thread) {
        if (thread.getState() != Thread.State.WAITING) {
            return false;
        }
        boolean sawWait = false;
        boolean sawCloseAndAwait = false;
        for (final StackTraceElement frame : thread.getStackTrace()) {
            final String method = frame.getMethodName();
            if ("wait".equals(method) || "wait0".equals(method)) {
                sawWait = true;
            } else if ("closeAndAwait".equals(method)) {
                sawCloseAndAwait = true;
            }
        }
        return sawWait && sawCloseAndAwait && thread.getState() == Thread.State.WAITING;
    }

    // --- 1. DaoUtil.withPinnedDataSource / pinnedDataSource ---

    @Test
    public void nestedJoinDeletesRestoreTheCallingObserverAfterFailure() throws SQLException {
        final RevParentDao first = mock(RevParentDao.class);
        final RevParentDao other = mock(RevParentDao.class);
        final List<String> outer = new ArrayList<>();
        final List<String> inner = new ArrayList<>();
        final SQLException failure = new SQLException("worker failed");

        final DataSource route = mock(DataSource.class);
        final int result = DaoUtil.withJoinDeleteObserver(first, (names, count, source) -> {
            assertSame(route, source);
            assertEquals(1, count);
            outer.addAll(names);
        }, () -> {
            DaoUtil.completedJoinDeletes(first, () -> List.of("before"), 1, route, null);
            DaoUtil.completedJoinDeletes(other, () -> List.of("ignored"), 1, route, null);
            assertSame(failure, assertThrows(SQLException.class, () -> DaoUtil.withJoinDeleteObserver(first, (names, count, source) -> {
                assertNull(count);
                inner.addAll(names);
            }, () -> {
                DaoUtil.completedJoinDeletes(first, () -> List.of("inside"), 0, route, failure);
                throw failure;
            })));
            DaoUtil.completedJoinDeletes(first, () -> List.of("after"), 1, route, null);
            return 2;
        });
        DaoUtil.completedJoinDeletes(first, () -> List.of("outside"), 1, route, null);

        assertEquals(2, result);
        assertEquals(List.of("before", "after"), outer);
        assertEquals(List.of("inside"), inner);
    }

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
                long.class, Long.class, BigInteger.class, UUID.class, LocalDate.class, AtomicInteger.class, AtomicLong.class, AtomicBoolean.class)) {
            assertFalse(DaoUtil.mayHaveKeyAliases(exact), "Expected exact (no aliases) for " + exact);
        }

        // Enum names, like other text keys, are compared using the column's collation.
        for (final Class<?> aliasable : Arrays.<Class<?>> asList(byte[].class, BigDecimal.class, CustomBigDecimal.class, CustomScalarId.class, Enum.class,
                SampleEnum.class, String.class, OffsetDateTime.class, null)) {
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

        // Obtaining an iterator or a view is not a change; writing through it is.
        final BatchUpsert.ValidatedBatchList<SimpleEntity> m3 = BatchUpsert.ValidatedBatchList.copyAndValidate(set);
        final ListIterator<SimpleEntity> m3It = m3.listIterator();
        assertTrue(m3.isUnmodified());
        m3It.next();
        m3It.set(e2);
        assertFalse(m3.isUnmodified());

        final BatchUpsert.ValidatedBatchList<SimpleEntity> m4 = BatchUpsert.ValidatedBatchList.copyAndValidate(set);
        final List<SimpleEntity> m4View = m4.subList(0, 1);
        assertTrue(m4.isUnmodified());
        m4View.set(0, e2);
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
    public void testCrudReadOpsCountWithBatchSizeCheckedAndUnchecked() throws Exception {
        // ReadOps.count(Condition) and UncheckedReadOps.count(Condition) declare ArithmeticException.
        assertTrue(Arrays.asList(ReadOps.class.getDeclaredMethod("count", Condition.class).getExceptionTypes()).contains(ArithmeticException.class),
                "ReadOps.count(Condition) must declare ArithmeticException");
        assertTrue(Arrays.asList(UncheckedReadOps.class.getDeclaredMethod("count", Condition.class).getExceptionTypes()).contains(ArithmeticException.class),
                "UncheckedReadOps.count(Condition) must declare ArithmeticException");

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

        // Part 2: Executor overloads validate joinEntityPropNames, null elements, and join keys BEFORE JoinTasks.transactionState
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

    // --- 12. JoinTasks unified wait-interruption tracking (submit & awaitAll double wait interruption) ---

    @Test
    public void testJoinTasksUnifiedWaitInterruptionRecordsAtMostOne() throws Exception {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:join_tasks_wait_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        final RevParentDao dao = mock(RevParentDao.class, CALLS_REAL_METHODS);
        doReturn(ds).when(dao).dataSource();

        final ExecutorService pool = Executors.newSingleThreadExecutor();
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final Thread caller = Thread.currentThread();
        final AtomicReference<Future<?>> future0Ref = new AtomicReference<>();
        final AtomicReference<Throwable> driverFailure = new AtomicReference<>();
        final AtomicReference<Thread> driverRef = new AtomicReference<>();

        // Submit 1st task onto worker thread, then interrupt caller and reject 2nd task.
        // Driver verifies wait interruption #1 happens in submit()'s future.get(), cancels future0 while
        // task 0 is still running so caller enters JoinAction.closeAndAwait(), then triggers wait
        // interruption #2 inside closeAndAwait() before releasing task 0.
        final AtomicInteger submitCount = new AtomicInteger();
        final Executor rejectingSecond = cmd -> {
            if (submitCount.getAndIncrement() == 0) {
                future0Ref.set((Future<?>) cmd);
                pool.execute(cmd);
            } else {
                try {
                    assertTrue(started.await(5, TimeUnit.SECONDS));
                } catch (final InterruptedException e) {
                    Thread.currentThread().interrupt();
                }
                caller.interrupt(); // Wait interruption #1 (caught in submit()'s future.get()).
                final Thread driver = new Thread(() -> {
                    try {
                        // Wait until future.get() consumed interrupt #1 and parked on retry.
                        assertTrue(awaitCondition(() -> !caller.isInterrupted() && caller.getState() == Thread.State.WAITING, 5_000),
                                "caller must consume first interrupt in future.get() and re-enter WAITING");
                        // Cancel future0 while task 0 is still running -> submit() enters JoinAction.closeAndAwait().
                        assertTrue(future0Ref.get().cancel(false));
                        assertTrue(awaitCondition(() -> isWaitingInCloseAndAwait(caller), 5_000),
                                "caller must enter Object.wait() inside JoinAction.closeAndAwait()");
                        // Wait interruption #2 (caught inside JoinAction.closeAndAwait()).
                        caller.interrupt();
                        assertTrue(awaitCondition(() -> !caller.isInterrupted() && isWaitingInCloseAndAwait(caller), 5_000),
                                "closeAndAwait() must catch second interrupt and resume waiting");
                    } catch (final Throwable t) {
                        driverFailure.set(t);
                    } finally {
                        release.countDown();
                    }
                }, "join-submit-double-interrupt-driver");
                driverRef.set(driver);
                driver.start();
                throw new RejectedExecutionException("second-rejected");
            }
        };

        try {
            Thread.interrupted();
            final RejectedExecutionException thrown = assertThrows(RejectedExecutionException.class,
                    () -> JoinTasks.load(dao, List.of("ones", "twos"), rejectingSecond, prop -> {
                        started.countDown();
                        try {
                            release.await(5, TimeUnit.SECONDS);
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }));

            // join() can consume the restored interrupt if the driver has not exited yet.
            final boolean interrupted = Thread.interrupted();
            if (driverRef.get() != null) {
                driverRef.get().join(5_000);
            }
            assertNull(driverFailure.get(), () -> "driver failed: " + driverFailure.get());
            assertTrue(interrupted, "Caller interrupt status must be restored");
            final long waitInterruptCount = Arrays.stream(thrown.getSuppressed()).filter(InterruptedException.class::isInstance).count();
            assertEquals(1, waitInterruptCount, "At most one wait InterruptedException should be attached across future.get() and closeAndAwait()");
            assertTrue(Arrays.stream(thrown.getSuppressed()).anyMatch(CancellationException.class::isInstance),
                    "CancellationException must also be recorded on the rejection");
        } finally {
            Thread.interrupted();
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    public void testDaoUtilAwaitAllPostSubmitWaitInterruptionDedupAcrossGetAndCloseAndAwait() throws Exception {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:join_tasks_awaitall_wait_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        final RevParentDao dao = mock(RevParentDao.class, CALLS_REAL_METHODS);
        doReturn(ds).when(dao).dataSource();

        final ExecutorService pool = Executors.newSingleThreadExecutor();
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch release = new CountDownLatch(1);
        final Thread caller = Thread.currentThread();
        final AtomicReference<Future<?>> future0Ref = new AtomicReference<>();
        final AtomicReference<Throwable> driverFailure = new AtomicReference<>();
        final AtomicReference<Thread> driverRef = new AtomicReference<>();

        // Submit succeeds (no rejection), so JoinTasks.load enters DaoUtil.complete -> DaoUtil.awaitAll.
        // Interrupt #1 hits awaitAll's future.get(); cancellation drives awaitAll into JoinAction.closeAndAwait();
        // interrupt #2 hits closeAndAwait() and must be deduplicated rather than attached a second time.
        final Executor acceptingExecutor = cmd -> {
            future0Ref.set((Future<?>) cmd);
            pool.execute(cmd);
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
            } catch (final InterruptedException e) {
                Thread.currentThread().interrupt();
            }
            caller.interrupt(); // Wait interruption #1 (caught in awaitAll's future.get()).
            final Thread driver = new Thread(() -> {
                try {
                    assertTrue(awaitCondition(() -> !caller.isInterrupted() && caller.getState() == Thread.State.WAITING, 5_000),
                            "caller must consume first interrupt in awaitAll's future.get() and re-enter WAITING");
                    assertTrue(future0Ref.get().cancel(false));
                    assertTrue(awaitCondition(() -> isWaitingInCloseAndAwait(caller), 5_000),
                            "caller must enter Object.wait() inside JoinAction.closeAndAwait()");
                    caller.interrupt(); // Wait interruption #2 (caught inside closeAndAwait()).
                    assertTrue(awaitCondition(() -> !caller.isInterrupted() && isWaitingInCloseAndAwait(caller), 5_000),
                            "closeAndAwait() must catch second interrupt and resume waiting");
                } catch (final Throwable t) {
                    driverFailure.set(t);
                } finally {
                    release.countDown();
                }
            }, "join-awaitall-double-interrupt-driver");
            driverRef.set(driver);
            driver.start();
        };

        try {
            Thread.interrupted();
            final UncheckedInterruptedException thrown = assertThrows(UncheckedInterruptedException.class,
                    () -> JoinTasks.load(dao, List.of("ones"), acceptingExecutor, prop -> {
                        started.countDown();
                        try {
                            release.await(5, TimeUnit.SECONDS);
                        } catch (final InterruptedException e) {
                            Thread.currentThread().interrupt();
                        }
                    }));

            final boolean interrupted = Thread.interrupted();
            if (driverRef.get() != null) {
                driverRef.get().join(5_000);
            }
            assertNull(driverFailure.get(), () -> "driver failed: " + driverFailure.get());
            assertTrue(interrupted, "Caller interrupt status must be restored");
            assertTrue(thrown.getCause() instanceof InterruptedException);
            final Throwable primary = thrown.getCause();
            assertEquals(0, Arrays.stream(primary.getSuppressed()).filter(InterruptedException.class::isInstance).count(),
                    "Second wait InterruptedException in closeAndAwait() must be deduplicated");
            assertEquals(0, Arrays.stream(thrown.getSuppressed()).filter(InterruptedException.class::isInstance).count());
            assertTrue(Arrays.stream(primary.getSuppressed()).anyMatch(CancellationException.class::isInstance),
                    "CancellationException must remain suppressed on the first wait interruption");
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

    @Test
    void aStandaloneJoinHelperCanDelegateEachDistinctPropertyWithoutADataSource() {
        final UncheckedJoinOnly helper = mock(UncheckedJoinOnly.class, CALLS_REAL_METHODS);
        doReturn(RevParentUncheckedDao.class).when(helper).targetDaoInterface();
        doReturn(RevParent.class).when(helper).targetEntityClass();
        doReturn("rev_parent").when(helper).targetTableName();
        final RevParent parent = new RevParent(1L);

        helper.loadJoinEntities(parent, List.of("ones", "twos", "ones"));

        verify(helper).loadJoinEntities(parent, "ones", null);
        verify(helper).loadJoinEntities(parent, "twos", null);
    }

    @Test
    void missingJoinKeyValidationChecksEveryAbsentOwnerAndAllowsDelegationWithoutMetadata() {
        final RevParentDao dao = mock(RevParentDao.class);
        final RevParent valid = new RevParent(1L);
        final RevParent invalid = new RevParent(null);
        final List<String> absent = new ArrayList<>();
        assertFalse(DaoUtil.checkMissingJoinKeysAndCollectAbsent(dao, List.of("ones"), List.of(valid), absent));
        assertFalse(DaoUtil.checkMissingJoinKeysAndCollectAbsent(dao, List.of("ones"), valid, absent));
        doReturn(RevParentDao.class).when(dao).targetDaoInterface();
        doReturn(RevParent.class).when(dao).targetEntityClass();
        doReturn("rev_parent").when(dao).targetTableName();
        assertThrows(IllegalArgumentException.class, () -> DaoUtil.checkMissingJoinKeysAndCollectAbsent(dao, List.of("ones"), List.of(valid, invalid), absent));
        absent.clear();
        assertTrue(DaoUtil.checkMissingJoinKeysAndCollectAbsent(dao, List.of("id"), List.of(valid, invalid), absent));
        assertEquals(List.of("id"), absent);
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

    // --- 19. BatchUpsert: no ValidatedBatchList leak, non-aliasing, Set end-to-end, & mutating override ---

    @SuppressWarnings("unchecked")
    @Test
    public void testBatchUpsertNoValidatedBatchListLeakNonAliasingSetEndToEndAndMutatingOverride() throws SQLException {
        // Direct checks for all remaining ValidatedBatchList mutators and non-mutating iterator reads.
        final SimpleEntity a = new SimpleEntity(1L, "a");
        final SimpleEntity b = new SimpleEntity(2L, "b");
        final SimpleEntity c = new SimpleEntity(3L, "c");

        final BatchUpsert.ValidatedBatchList<SimpleEntity> readOnly = BatchUpsert.ValidatedBatchList.copyAndValidate(List.of(a, b));
        final Iterator<SimpleEntity> readIt = readOnly.iterator();
        assertSame(a, readIt.next());
        assertSame(b, readIt.next());
        assertTrue(readOnly.isUnmodified(), "read-only iteration must not mark ValidatedBatchList modified");

        final List<Consumer<BatchUpsert.ValidatedBatchList<SimpleEntity>>> mutators = List.of(l -> l.remove(0), l -> l.remove(a),
                BatchUpsert.ValidatedBatchList::removeFirst, BatchUpsert.ValidatedBatchList::removeLast, l -> l.removeRange(0, 1), l -> l.subList(0, 1).clear(),
                l -> l.removeAll(List.of(a)), l -> l.retainAll(List.of(a)), l -> l.removeIf(e -> e.getId() == 1L), BatchUpsert.ValidatedBatchList::clear,
                l -> l.replaceAll(e -> c), l -> l.sort(Comparator.comparing(SimpleEntity::getId)), l -> l.add(1, c), l -> l.addFirst(c), l -> l.addLast(c),
                l -> l.addAll(List.of(c)), l -> l.addAll(1, List.of(c)), l -> l.reversed().set(0, c), l -> l.reversed().add(c), l -> l.reversed().addFirst(c),
                l -> l.reversed().removeLast(), l -> {
                    final Iterator<SimpleEntity> it = l.reversed().iterator();
                    it.next();
                    it.remove();
                }, l -> {
                    final Iterator<SimpleEntity> it = l.iterator();
                    it.next();
                    it.remove();
                }, l -> {
                    final ListIterator<SimpleEntity> it = l.listIterator(1);
                    it.next();
                    it.set(c);
                }, l -> l.listIterator(1).add(c), l -> {
                    final ListIterator<SimpleEntity> it = l.listIterator(1);
                    it.previous();
                    it.remove();
                }, l -> l.subList(0, 2).set(0, c), l -> l.subList(1, 2).add(c), l -> l.subList(0, 1).remove(0), l -> l.subList(0, 2).addAll(List.of(c)),
                l -> l.subList(0, 2).removeIf(e -> e.getId() == 2L), l -> l.subList(0, 2).replaceAll(e -> c),
                l -> l.subList(0, 2).sort(Comparator.comparing(SimpleEntity::getId)), l -> l.subList(0, 2).subList(0, 1).clear(), l -> {
                    final ListIterator<SimpleEntity> it = l.subList(0, 2).listIterator();
                    it.next();
                    it.set(c);
                });
        for (final Consumer<BatchUpsert.ValidatedBatchList<SimpleEntity>> mutator : mutators) {
            final BatchUpsert.ValidatedBatchList<SimpleEntity> vbl = BatchUpsert.ValidatedBatchList.copyAndValidate(List.of(a, b));
            assertTrue(vbl.isUnmodified());
            mutator.accept(vbl);
            assertFalse(vbl.isUnmodified(), "every mutator must mark ValidatedBatchList modified");
        }

        // Reads, including those AbstractList implements through listIterator(), and merely obtaining an iterator or a view,
        // keep the list reusable without the second copy and null scan.
        final List<Consumer<BatchUpsert.ValidatedBatchList<SimpleEntity>>> readers = List.of(l -> l.indexOf(b), l -> l.lastIndexOf(a),
                l -> l.equals(List.of(a, b)), l -> l.hashCode(), l -> l.contains(c), l -> l.toString(), l -> l.listIterator(1), l -> {
                    final ListIterator<SimpleEntity> it = l.listIterator(2);
                    it.previous();
                    it.previous();
                }, l -> l.subList(0, 1), l -> l.subList(0, 2).indexOf(b), l -> l.subList(0, 2).get(1), l -> l.reversed().get(0), l -> l.reversed().indexOf(a),
                l -> l.stream().count());
        for (final Consumer<BatchUpsert.ValidatedBatchList<SimpleEntity>> reader : readers) {
            final BatchUpsert.ValidatedBatchList<SimpleEntity> vbl = BatchUpsert.ValidatedBatchList.copyAndValidate(List.of(a, b));
            reader.accept(vbl);
            assertTrue(vbl.isUnmodified(), "a read must not mark ValidatedBatchList modified");
            assertEquals(List.of(a, b), vbl);
        }

        // H2 end-to-end tests for CrudDao, UncheckedCrudDao, and MutatingBatchUpsertCrudDao.
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:batch_upsert_vbl_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        try (Connection conn = ds.getConnection()) {
            JdbcUtil.executeUpdate(conn, "CREATE TABLE simple_entity (id BIGINT PRIMARY KEY, name VARCHAR(64))");

            final SimpleCrudDao checkedDao = JdbcUtil.createDao(SimpleCrudDao.class, ds);
            final SimpleUncheckedCrudDao uncheckedDao = JdbcUtil.createDao(SimpleUncheckedCrudDao.class, ds);
            // Use a dynamic proxy over SimpleCrudDao rather than declaring a DAO interface overriding batchUpsert
            // in package com.landawn.abacus.jdbc.dao, which JdbcUtilColumnConverterLifecycleTest scans.
            final AtomicReference<Consumer<Collection<? extends SimpleEntity>>> mutatingHook = new AtomicReference<>();
            final AtomicReference<Collection<?>> insertArgument = new AtomicReference<>();
            final SimpleCrudDao mutatingDao = (SimpleCrudDao) java.lang.reflect.Proxy.newProxyInstance(SimpleCrudDao.class.getClassLoader(),
                    new Class<?>[] { SimpleCrudDao.class }, (proxy, method, args) -> {
                        if ("batchInsert".equals(method.getName())) {
                            insertArgument.set((Collection<?>) args[0]);
                        }
                        if ("batchUpsert".equals(method.getName())) {
                            if (args != null && args.length == 3) {
                                final Consumer<Collection<? extends SimpleEntity>> hook = mutatingHook.get();
                                if (hook != null) {
                                    hook.accept((Collection<? extends SimpleEntity>) args[0]);
                                }
                            }
                            return java.lang.reflect.InvocationHandler.invokeDefault(proxy, method, args);
                        }
                        try {
                            return method.invoke(checkedDao, args);
                        } catch (final java.lang.reflect.InvocationTargetException e) {
                            throw e.getCause();
                        }
                    });

            // 1) Checked CrudDao batchUpsert(Set, batchSize) all-insert returns a plain ArrayList (never ValidatedBatchList),
            // and re-passing the returned list back into batchUpsert works and is not aliased.
            final Set<SimpleEntity> checkedSet = new LinkedHashSet<>(List.of(new SimpleEntity(1L, "one"), new SimpleEntity(2L, "two")));
            final List<SimpleEntity> checkedInserted = checkedDao.batchUpsert(checkedSet, 10);
            assertEquals(ArrayList.class, checkedInserted.getClass(), "all-insert batchUpsert must return a plain ArrayList");
            assertEquals(2, checkedInserted.size());

            checkedInserted.get(0).setName("one-updated");
            final List<SimpleEntity> checkedRepassed = checkedDao.batchUpsert(checkedInserted, 10);
            assertEquals(ArrayList.class, checkedRepassed.getClass());
            assertNotSame(checkedInserted, checkedRepassed);
            assertEquals("one-updated", checkedDao.getOrNull(1L).getName());

            // Re-passing a returned all-insert list after mutating element 0 to null must fail validation.
            final List<SimpleEntity> freshChecked = checkedDao.batchUpsert(new LinkedHashSet<>(List.of(new SimpleEntity(3L, "three"))), 10);
            assertEquals(ArrayList.class, freshChecked.getClass());
            freshChecked.set(0, null);
            assertThrows(IllegalArgumentException.class, () -> checkedDao.batchUpsert(freshChecked, 10));

            // 2) UncheckedCrudDao batchUpsert(Set, batchSize) end-to-end (all-insert + mixed insert/update).
            final Set<SimpleEntity> uncheckedSet = new LinkedHashSet<>(List.of(new SimpleEntity(10L, "ten"), new SimpleEntity(11L, "eleven")));
            final List<SimpleEntity> uncheckedInserted = uncheckedDao.batchUpsert(uncheckedSet, 10);
            assertEquals(ArrayList.class, uncheckedInserted.getClass());
            assertEquals(2, uncheckedInserted.size());
            assertEquals("ten", uncheckedDao.getOrNull(10L).getName());

            final Set<SimpleEntity> mixedSet = new LinkedHashSet<>(List.of(new SimpleEntity(10L, "ten-v2"), new SimpleEntity(12L, "twelve")));
            final List<SimpleEntity> uncheckedMixed = uncheckedDao.batchUpsert(mixedSet, 10);
            assertEquals(ArrayList.class, uncheckedMixed.getClass());
            assertEquals("ten-v2", uncheckedDao.getOrNull(10L).getName());
            assertEquals("twelve", uncheckedDao.getOrNull(12L).getName());

            // 3) Overriding 3-arg batchUpsert to mutate the handed-off ValidatedBatchList before super.batchUpsert(...).
            try {
                // set(0, null) -> re-validated -> IAE
                mutatingHook.set(entities -> ((List<SimpleEntity>) entities).set(0, null));
                assertThrows(IllegalArgumentException.class,
                        () -> mutatingDao.batchUpsert(new LinkedHashSet<>(List.of(new SimpleEntity(20L, "x"), new SimpleEntity(21L, "y"))), 10));

                // add(int, null) -> re-validated -> IAE
                mutatingHook.set(entities -> ((List<SimpleEntity>) entities).add(1, null));
                assertThrows(IllegalArgumentException.class,
                        () -> mutatingDao.batchUpsert(new LinkedHashSet<>(List.of(new SimpleEntity(20L, "x"), new SimpleEntity(21L, "y"))), 10));

                // clear() -> empty result, no rows inserted
                mutatingHook.set(Collection::clear);
                final List<SimpleEntity> clearedResult = mutatingDao
                        .batchUpsert(new LinkedHashSet<>(List.of(new SimpleEntity(22L, "x"), new SimpleEntity(23L, "y"))), 10);
                assertEquals(ArrayList.class, clearedResult.getClass());
                assertTrue(clearedResult.isEmpty());
                assertNull(checkedDao.getOrNull(22L));

                // remove(0) -> inserts only remaining element, returned plain ArrayList not aliased to override's reference
                final AtomicReference<Collection<? extends SimpleEntity>> capturedRef = new AtomicReference<>();
                mutatingHook.set(entities -> {
                    capturedRef.set(entities);
                    ((List<SimpleEntity>) entities).remove(0);
                });
                final List<SimpleEntity> removedResult = mutatingDao
                        .batchUpsert(new LinkedHashSet<>(List.of(new SimpleEntity(24L, "skip"), new SimpleEntity(25L, "keep"))), 10);
                assertEquals(ArrayList.class, removedResult.getClass());
                assertNotSame(capturedRef.get(), removedResult);
                assertEquals(1, removedResult.size());
                assertEquals(25L, removedResult.getFirst().getId());
                assertNull(checkedDao.getOrNull(24L));
                assertNotNull(checkedDao.getOrNull(25L));

                // iterator().remove() -> inserts only remaining element, returned plain ArrayList not aliased
                mutatingHook.set(entities -> {
                    capturedRef.set(entities);
                    final Iterator<? extends SimpleEntity> it = entities.iterator();
                    it.next();
                    it.remove();
                });
                final List<SimpleEntity> iterRemovedResult = mutatingDao
                        .batchUpsert(new LinkedHashSet<>(List.of(new SimpleEntity(26L, "skip"), new SimpleEntity(27L, "keep"))), 10);
                assertEquals(ArrayList.class, iterRemovedResult.getClass());
                assertNotSame(capturedRef.get(), iterRemovedResult);
                assertEquals(1, iterRemovedResult.size());
                assertEquals(27L, iterRemovedResult.getFirst().getId());
                assertNull(checkedDao.getOrNull(26L));
                assertNotNull(checkedDao.getOrNull(27L));

                // Unmodified reuse path marks ValidatedBatchList consumed and still returns plain non-aliased ArrayList.
                mutatingHook.set(capturedRef::set);
                final List<SimpleEntity> reusedResult = mutatingDao
                        .batchUpsert(new LinkedHashSet<>(List.of(new SimpleEntity(28L, "first"), new SimpleEntity(29L, "second"))), 10);
                assertEquals(ArrayList.class, reusedResult.getClass());
                assertNotSame(capturedRef.get(), reusedResult);
                assertEquals(ArrayList.class, insertArgument.get().getClass());
                assertNotSame(capturedRef.get(), insertArgument.get());
                assertNotSame(insertArgument.get(), reusedResult);
                insertArgument.get().clear();
                assertEquals(2, reusedResult.size());
                assertTrue(capturedRef.get() instanceof BatchUpsert.ValidatedBatchList);
                final BatchUpsert.ValidatedBatchList<SimpleEntity> consumed = (BatchUpsert.ValidatedBatchList<SimpleEntity>) capturedRef.get();
                assertFalse(consumed.isUnmodified(), "ValidatedBatchList must be marked consumed so it can never be reused on a second call");

                // Re-passing a consumed captured ValidatedBatchList mutated to hold null must trigger re-validation and throw IAE.
                consumed.set(0, null);
                assertThrows(IllegalArgumentException.class, () -> checkedDao.batchUpsert(consumed, 10));
                assertThrows(IllegalArgumentException.class, () -> checkedDao.batchUpsert(consumed, List.of("id"), 10));
            } finally {
                mutatingHook.set(null);
            }
        }
    }

    // --- 20. DaoUtil.disposableRowConsumer / ReadOps.foreach / UncheckedReadOps.foreach for non-bean targetEntityClass ---

    @Test
    public void testDisposableRowConsumerAndForeachAgainstResultSetForNonBeanTargetEntityClass() throws SQLException {
        final StringDao checkedStringDao = mock(StringDao.class, CALLS_REAL_METHODS);
        doReturn(String.class).when(checkedStringDao).targetEntityClass();

        final UncheckedStringDao uncheckedStringDao = mock(UncheckedStringDao.class, CALLS_REAL_METHODS);
        doReturn(String.class).when(uncheckedStringDao).targetEntityClass();

        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:non_bean_foreach_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        try (Connection conn = ds.getConnection();
             PreparedStatement ps = conn.prepareStatement("SELECT 'hello' AS val")) {
            // Direct DaoUtil.disposableRowConsumer execution against a real ResultSet.
            final List<Object> directCaptured = new ArrayList<>();
            final Jdbc.RowConsumer directConsumer = DaoUtil.disposableRowConsumer(checkedStringDao, row -> directCaptured.add(row.get(0)));
            try (ResultSet rs = ps.executeQuery()) {
                assertTrue(rs.next());
                directConsumer.accept(rs);
            }
            assertEquals(List.of("hello"), directCaptured);

            // ReadOps.foreach (both 2-arg and 3-arg) passing RowConsumer executed against a real ResultSet.
            final Condition cond = Filters.alwaysTrue();
            final List<Object> checkedCaptured = new ArrayList<>();
            doAnswer(inv -> {
                final Jdbc.RowConsumer rc = inv.getArgument(1);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    rc.accept(rs);
                }
                return null;
            }).when(checkedStringDao).forEach(eq(cond), any(Jdbc.RowConsumer.class));
            doAnswer(inv -> {
                final Jdbc.RowConsumer rc = inv.getArgument(2);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    rc.accept(rs);
                }
                return null;
            }).when(checkedStringDao).forEach(eq(List.of("val")), eq(cond), any(Jdbc.RowConsumer.class));

            checkedStringDao.foreach(cond, row -> checkedCaptured.add(row.get(0)));
            checkedStringDao.foreach(List.of("val"), cond, row -> checkedCaptured.add(row.get(0)));
            assertEquals(List.of("hello", "hello"), checkedCaptured);

            // UncheckedReadOps.foreach (both 2-arg and 3-arg) passing RowConsumer executed against a real ResultSet.
            final List<Object> uncheckedCaptured = new ArrayList<>();
            doAnswer(inv -> {
                final Jdbc.RowConsumer rc = inv.getArgument(1);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    rc.accept(rs);
                }
                return null;
            }).when(uncheckedStringDao).forEach(eq(cond), any(Jdbc.RowConsumer.class));
            doAnswer(inv -> {
                final Jdbc.RowConsumer rc = inv.getArgument(2);
                try (ResultSet rs = ps.executeQuery()) {
                    assertTrue(rs.next());
                    rc.accept(rs);
                }
                return null;
            }).when(uncheckedStringDao).forEach(eq(List.of("val")), eq(cond), any(Jdbc.RowConsumer.class));

            uncheckedStringDao.foreach(cond, row -> uncheckedCaptured.add(row.get(0)));
            uncheckedStringDao.foreach(List.of("val"), cond, row -> uncheckedCaptured.add(row.get(0)));
            assertEquals(List.of("hello", "hello"), uncheckedCaptured);
        }
    }

    // --- 21. Dao.mergeAndUpdate crud.update(row) > 1 DuplicateResultException & UncheckedDao parity ---

    @Test
    public void testCrudDaoAndUncheckedDaoUpsertMultiRowUpdateDuplicateResultAndMatchPreservation() throws SQLException {
        final Condition idCond = Filters.eq("id", 1L);
        final Condition codeCond = Filters.eq("code", "A");

        // Checked CrudDao with non-null ID: crud.update(row) > 1 -> DuplicateResultException.
        final SimpleCrudDao checkedCrud = mock(SimpleCrudDao.class, CALLS_REAL_METHODS);
        doReturn(mock(DataSource.class)).when(checkedCrud).dataSource();
        doReturn(SimpleEntity.class).when(checkedCrud).targetEntityClass();
        doReturn(Optional.of(new SimpleEntity(1L, "old"))).when(checkedCrud).findOnlyOne(any(Condition.class));
        doReturn(2).when(checkedCrud).update(any(SimpleEntity.class));
        assertThrows(DuplicateResultException.class, () -> checkedCrud.upsert(new SimpleEntity(1L, "new"), idCond));
        assertThrows(DuplicateResultException.class, () -> checkedCrud.upsert(new SimpleEntity(1L, "new")));

        // Unchecked CrudDao with non-null ID: crud.update(row) > 1 -> DuplicateResultException.
        final SimpleUncheckedCrudDao uncheckedCrud = mock(SimpleUncheckedCrudDao.class, CALLS_REAL_METHODS);
        doReturn(mock(DataSource.class)).when(uncheckedCrud).dataSource();
        doReturn(SimpleEntity.class).when(uncheckedCrud).targetEntityClass();
        doReturn(Optional.of(new SimpleEntity(1L, "old"))).when(uncheckedCrud).findOnlyOne(any(Condition.class));
        doReturn(2).when(uncheckedCrud).update(any(SimpleEntity.class));
        assertThrows(DuplicateResultException.class, () -> uncheckedCrud.upsert(new SimpleEntity(1L, "new"), idCond));
        assertThrows(DuplicateResultException.class, () -> uncheckedCrud.upsert(new SimpleEntity(1L, "new")));
        assertThrows(DuplicateResultException.class, () -> uncheckedCrud.upsert(new SimpleEntity(1L, "new"), List.of("id")));

        // Checked & unchecked CrudDao on ids.isEmpty() branch: crud.update(row) > 1 -> DuplicateResultException.
        final NoIdCrudDao noIdCheckedCrud = mock(NoIdCrudDao.class, CALLS_REAL_METHODS);
        doReturn(mock(DataSource.class)).when(noIdCheckedCrud).dataSource();
        doReturn(NoIdUpsertItem.class).when(noIdCheckedCrud).targetEntityClass();
        doReturn(Optional.of(new NoIdUpsertItem("A", "old"))).when(noIdCheckedCrud).findOnlyOne(codeCond);
        doReturn(2).when(noIdCheckedCrud).update(any(NoIdUpsertItem.class));
        assertThrows(DuplicateResultException.class, () -> noIdCheckedCrud.upsert(new NoIdUpsertItem("A", "new"), codeCond));

        final NoIdUncheckedCrudDao noIdUncheckedCrud = mock(NoIdUncheckedCrudDao.class, CALLS_REAL_METHODS);
        doReturn(mock(DataSource.class)).when(noIdUncheckedCrud).dataSource();
        doReturn(NoIdUpsertItem.class).when(noIdUncheckedCrud).targetEntityClass();
        doReturn(Optional.of(new NoIdUpsertItem("A", "old"))).when(noIdUncheckedCrud).findOnlyOne(codeCond);
        doReturn(2).when(noIdUncheckedCrud).update(any(NoIdUpsertItem.class));
        assertThrows(DuplicateResultException.class, () -> noIdUncheckedCrud.upsert(new NoIdUpsertItem("A", "new"), codeCond));

        // UncheckedDao non-CRUD multi-row update -> DuplicateResultException (both no-ID and nullable-ID paths).
        final NoIdUncheckedUpsertDao uncheckedNoIdDao = mock(NoIdUncheckedUpsertDao.class, CALLS_REAL_METHODS);
        doReturn(mock(DataSource.class)).when(uncheckedNoIdDao).dataSource();
        doReturn(NoIdUpsertItem.class).when(uncheckedNoIdDao).targetEntityClass();
        doReturn(Optional.of(new NoIdUpsertItem("A", "old"))).when(uncheckedNoIdDao).findOnlyOne(codeCond);
        doReturn(2).when(uncheckedNoIdDao).update(any(NoIdUpsertItem.class), eq(codeCond));
        assertThrows(DuplicateResultException.class, () -> uncheckedNoIdDao.upsert(new NoIdUpsertItem("A", "new"), codeCond));

        final SimpleUncheckedDao uncheckedNullableIdDao = mock(SimpleUncheckedDao.class, CALLS_REAL_METHODS);
        doReturn(mock(DataSource.class)).when(uncheckedNullableIdDao).dataSource();
        doReturn(SimpleEntity.class).when(uncheckedNullableIdDao).targetEntityClass();
        final Condition nameCond = Filters.eq("name", "dup");
        doReturn(Optional.of(new SimpleEntity(null, "dup"))).when(uncheckedNullableIdDao).findOnlyOne(nameCond);
        doReturn(2).when(uncheckedNullableIdDao).update(any(SimpleEntity.class), anyCollection(), eq(nameCond));
        assertThrows(DuplicateResultException.class, () -> uncheckedNullableIdDao.upsert(new SimpleEntity(null, "newName"), nameCond));

        // UncheckedDao H2 integration: no-ID upsert(entity, matchPropNames) preserves stored match spelling.
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:unchecked_dao_upsert_preserve_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        try (Connection conn = ds.getConnection()) {
            JdbcUtil.executeUpdate(conn, "CREATE TABLE no_id_upsert_item (code VARCHAR_IGNORECASE(32), val VARCHAR(64))");
            JdbcUtil.executeUpdate(conn, "INSERT INTO no_id_upsert_item VALUES ('ABC', 'old')");

            final NoIdUncheckedUpsertDao h2UncheckedDao = JdbcUtil.createDao(NoIdUncheckedUpsertDao.class, ds);
            final NoIdUpsertItem updated = h2UncheckedDao.upsert(new NoIdUpsertItem("abc", "new"), List.of("code"));
            assertEquals("ABC", updated.getCode(), "stored match column value must be preserved by UncheckedDao.upsert");
            assertEquals("new", updated.getVal());
            assertEquals("ABC", h2UncheckedDao.findOnlyOne(Filters.eq("code", "abc")).orElseThrow().getCode());
        }
    }

    // --- 22. Unchecked parity for composite-ID batchRefresh, composite-ID refresh projection, & count(ids, batchSize) ---

    @SuppressWarnings("unchecked")
    @Test
    public void testUncheckedCrudReadOpsCompositeRefreshAndCountOverflowAndSqlTranslation() throws SQLException {
        // Composite-ID batchRefresh on UncheckedCrudDao (no heap pollution / no batchGet call).
        final UncheckedRecordCompositeCrudDao uncheckedCompDao = mock(UncheckedRecordCompositeCrudDao.class, CALLS_REAL_METHODS);
        doReturn(CompEntity.class).when(uncheckedCompDao).targetEntityClass();

        final CompEntity db1 = new CompEntity(1L, 10L, "fresh1");
        final CompEntity db2 = new CompEntity(1L, 20L, "fresh2");
        doReturn(List.of(db1, db2)).when(uncheckedCompDao).list(anyCollection(), any(Condition.class));

        final CompEntity e1 = new CompEntity(1L, 10L, "stale1");
        final CompEntity e2 = new CompEntity(1L, 20L, "stale2");
        assertEquals(2, uncheckedCompDao.batchRefresh(List.of(e1, e2), List.of("name"), 10));
        assertEquals("fresh1", e1.getName());
        assertEquals("fresh2", e2.getName());
        verify(uncheckedCompDao, times(1)).list(anyCollection(), any(Condition.class));

        // Composite-ID refresh(entity, propNames) projection on both checked & unchecked DAOs (selects ONLY requested props).
        final RecordCompositeCrudDao checkedCompDao = mock(RecordCompositeCrudDao.class, CALLS_REAL_METHODS);
        doReturn(CompEntity.class).when(checkedCompDao).targetEntityClass();
        doReturn(Optional.of(new CompEntity(null, null, "checked-new"))).when(checkedCompDao).findOnlyOne(anyCollection(), any(Condition.class));

        final CompEntity checkedTarget = new CompEntity(1L, 10L, "old");
        assertTrue(checkedCompDao.refresh(checkedTarget, List.of("NAME")));
        assertEquals("checked-new", checkedTarget.getName());
        assertEquals(1L, checkedTarget.getTenantId());
        assertEquals(10L, checkedTarget.getItemId());
        final ArgumentCaptor<Collection<String>> checkedCompProps = ArgumentCaptor.forClass(Collection.class);
        verify(checkedCompDao).findOnlyOne(checkedCompProps.capture(), any(Condition.class));
        assertEquals(List.of("name"), List.copyOf(checkedCompProps.getValue()));

        doReturn(Optional.of(new CompEntity(null, null, "unchecked-new"))).when(uncheckedCompDao).findOnlyOne(anyCollection(), any(Condition.class));
        final CompEntity uncheckedTarget = new CompEntity(2L, 20L, "old");
        assertTrue(uncheckedCompDao.refresh(uncheckedTarget, List.of("NAME")));
        assertEquals("unchecked-new", uncheckedTarget.getName());
        assertEquals(2L, uncheckedTarget.getTenantId());
        assertEquals(20L, uncheckedTarget.getItemId());
        final ArgumentCaptor<Collection<String>> uncheckedCompProps = ArgumentCaptor.forClass(Collection.class);
        verify(uncheckedCompDao).findOnlyOne(uncheckedCompProps.capture(), any(Condition.class));
        assertEquals(List.of("name"), List.copyOf(uncheckedCompProps.getValue()));

        // UncheckedCrudReadOps.count(ids, batchSize) ArithmeticException overflow and SQLException -> UncheckedSQLException.
        final SimpleUncheckedCrudDao overflowDao = mock(SimpleUncheckedCrudDao.class, CALLS_REAL_METHODS);
        doReturn(SimpleEntity.class).when(overflowDao).targetEntityClass();
        final AtomicInteger callIdx = new AtomicInteger();
        doAnswer(inv -> callIdx.getAndIncrement() == 0 ? Integer.MAX_VALUE : 1).when(overflowDao).count(any(Condition.class));
        assertThrows(ArithmeticException.class, () -> overflowDao.count(List.of(1L, 2L), 1));

        final SimpleUncheckedCrudDao sqlFailDao = mock(SimpleUncheckedCrudDao.class, CALLS_REAL_METHODS);
        doReturn(SimpleEntity.class).when(sqlFailDao).targetEntityClass();
        final SQLException sqlEx = new SQLException("count-boom");
        doAnswer(inv -> sneakyThrow(sqlEx)).when(sqlFailDao).count(any(Condition.class));
        final UncheckedSQLException wrapped = assertThrows(UncheckedSQLException.class, () -> sqlFailDao.count(List.of(1L), 1));
        assertSame(sqlEx, wrapped.getCause());
    }

    // --- 23. Transactional delete read capabilities and duplicate suppression for submitted tasks ---

    @Test
    void transactionExecutorDeletesRequireUncheckedReadsJustLikeSequentialDeletes() {
        final UncheckedJoinOnly dao = mock(UncheckedJoinOnly.class,
                withSettings().extraInterfaces(CheckedReadOnlyRevParentDao.class).defaultAnswer(CALLS_REAL_METHODS));
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:delete_capability_" + System.nanoTime());
        doReturn(ds).when((DaoBase<?, ?>) dao).dataSource();
        doReturn(RevParentUncheckedDao.class).when(dao).targetDaoInterface();
        doReturn(RevParent.class).when(dao).targetEntityClass();
        doReturn("rev_parent").when(dao).targetTableName();
        final RevParent parent = new RevParent(1L);
        final List<String> names = List.of("ones", "twos");
        try (SqlTransaction tx = JdbcUtil.beginTransaction(ds)) {
            for (final UnsupportedOperationException error : List.of(
                    assertThrows(UnsupportedOperationException.class, () -> dao.deleteJoinEntities(parent, names)),
                    assertThrows(UnsupportedOperationException.class, () -> dao.deleteJoinEntities(parent, names, Runnable::run)),
                    assertThrows(UnsupportedOperationException.class, () -> dao.deleteJoinEntities(List.of(parent), names)),
                    assertThrows(UnsupportedOperationException.class, () -> dao.deleteJoinEntities(List.of(parent), names, Runnable::run)))) {
                assertTrue(error.getMessage().contains("UncheckedReadOps"));
            }
            tx.commit();
        }
    }

    @Test
    public void testDaoUtilRequireReadOpsAndCollectSubmittedTaskFailureWrappedDuplicateSuppression() {
        // UncheckedJoinEntityHelper (implementing UncheckedJoinEntityDeleteOps) without UncheckedReadOps must require UncheckedReadOps.
        final UncheckedJoinOnly deleteOnlyHelper = mock(UncheckedJoinOnly.class);
        final UnsupportedOperationException uoe1 = assertThrows(UnsupportedOperationException.class, () -> DaoUtil.getReadOps(deleteOnlyHelper));
        assertTrue(uoe1.getMessage().contains("UncheckedReadOps"), uoe1.getMessage());

        // Even when paired with a checked ReadOps, UncheckedJoinEntityDeleteOps must still require UncheckedReadOps.
        final UncheckedJoinOnly deleteWithCheckedRead = mock(UncheckedJoinOnly.class, withSettings().extraInterfaces(CheckedReadOnlyRevParentDao.class));
        final UnsupportedOperationException uoe2 = assertThrows(UnsupportedOperationException.class, () -> DaoUtil.getReadOps(deleteWithCheckedRead));
        assertTrue(uoe2.getMessage().contains("UncheckedReadOps"), uoe2.getMessage());

        final RevParentUncheckedDao fullUnchecked = mock(RevParentUncheckedDao.class);
        assertSame(fullUnchecked, DaoUtil.getReadOps(fullUnchecked));

        // DaoUtil.collectSubmittedTaskFailure: primary wrapper's unwrapped cause already suppresses dupSql;
        // a later wrapped duplicate carrying a cleanup failure must transfer cleanup onto dupSql without duplicating.
        final SQLException primarySql = new SQLException("primary-sql");
        final SQLException dupSql = new SQLException("dup-sql");
        primarySql.addSuppressed(dupSql);
        final CompletionException primaryWrapper = new CompletionException(primarySql);

        final UncheckedSQLException dupWrapper = new UncheckedSQLException(dupSql);
        final IOException cleanupFailure = new IOException("dup-cleanup");
        dupWrapper.addSuppressed(cleanupFailure);

        final Throwable collected = DaoUtil.collectSubmittedTaskFailure(primaryWrapper, new ExecutionException(dupWrapper));
        assertSame(primaryWrapper, collected);
        assertEquals(0, primaryWrapper.getSuppressed().length, "wrapped duplicate already suppressed on unwrapped primary must not be re-added");
        assertTrue(Arrays.asList(dupSql.getSuppressed()).contains(cleanupFailure), "cleanup failure on wrapper must transfer to underlying dupSql");

        // Same-identity wrappers in collectSubmittedTaskFailure must not self-suppress, and must transfer cleanup failures.
        final SQLException sharedSql = new SQLException("shared-sql");
        final CompletionException firstCarrier = new CompletionException(sharedSql);
        final CompletionException secondCarrier = new CompletionException(sharedSql);
        final IOException secondCleanup = new IOException("second-cleanup");
        secondCarrier.addSuppressed(secondCleanup);

        final Throwable sameCollected = DaoUtil.collectSubmittedTaskFailure(firstCarrier, new ExecutionException(secondCarrier));
        assertSame(firstCarrier, sameCollected);
        assertEquals(0, firstCarrier.getSuppressed().length);
        assertTrue(Arrays.asList(sharedSql.getSuppressed()).contains(secondCleanup));
    }

    // --- 24. JoinTasks.runPinned outer pin preservation & pinning across loadJoinEntitiesIfAbsent(Class), JoinLoader, and parent+join reads ---

    @Test
    public void testJoinTasksRunPinnedPreservesOuterPinAndPinsIfAbsentJoinLoaderAndParentReads() throws SQLException {
        // Part 1: JoinTasks.runPinned and callPinned must NOT override an outer pin or re-query dataSource() on a custom DaoBase.
        final DataSource ds1 = mock(DataSource.class);
        final DataSource ds2 = mock(DataSource.class);
        final RevParentDao customDao = mock(RevParentDao.class, CALLS_REAL_METHODS);
        final RevParentDao nested = mock(RevParentDao.class);
        doReturn(ds2).when(nested).dataSource();
        final AtomicInteger customDsCalls = new AtomicInteger();
        doAnswer(inv -> {
            customDsCalls.incrementAndGet();
            return ds2;
        }).when(customDao).dataSource();

        DaoUtil.withPinnedDataSource(customDao, ds1, () -> {
            JoinTasks.runPinned(customDao, () -> assertSame(ds1, DaoUtil.pinnedDataSource(customDao)));
            final String v = JoinTasks.callPinned(customDao, () -> {
                // A failed nested lookup must not let the outer helper populate a cached parent.
                final SQLException failure = new SQLException("nested lookup failed");
                assertSame(failure, assertThrows(SQLException.class, () -> JoinTasks.callPinned(nested, () -> {
                    assertTrue(DaoUtil.isReadingJoinParent(nested));
                    assertSame(ds2, DaoUtil.pinnedDataSource(nested));
                    throw failure;
                })));
                assertTrue(DaoUtil.isReadingJoinParent(customDao));
                assertFalse(DaoUtil.isReadingJoinParent(nested));
                assertSame(ds1, DaoUtil.pinnedDataSource(customDao));
                return "pinned";
            });
            assertEquals("pinned", v);
            assertFalse(DaoUtil.isReadingJoinParent(customDao));
            return null;
        });
        assertEquals(0, customDsCalls.get(), "nested runPinned/callPinned must not re-query dataSource() when an outer pin is active");
        assertNull(DaoUtil.pinnedDataSource(customDao));

        // Outside an outer pin, runPinned/callPinned resolves dataSource() once and clears the pin afterward.
        JoinTasks.runPinned(customDao, () -> assertSame(ds2, DaoUtil.pinnedDataSource(customDao)));
        assertEquals(1, customDsCalls.get());
        assertNull(DaoUtil.pinnedDataSource(customDao));

        // Part 2: H2 routing tests across DB A vs DB B for checked and unchecked DAOs.
        final JdbcDataSource dsA = new JdbcDataSource();
        dsA.setURL("jdbc:h2:mem:pin_all_reads_a_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        final JdbcDataSource dsB = new JdbcDataSource();
        dsB.setURL("jdbc:h2:mem:pin_all_reads_b_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        try (Connection connA = dsA.getConnection();
             Connection connB = dsB.getConnection()) {
            for (final Connection c : List.of(connA, connB)) {
                final String tag = c == connA ? "from-A" : "from-B";
                JdbcUtil.executeUpdate(c, "CREATE TABLE rev_parent (id BIGINT PRIMARY KEY)");
                JdbcUtil.executeUpdate(c, "CREATE TABLE rev_child_one (parent_id BIGINT, label VARCHAR(64))");
                JdbcUtil.executeUpdate(c, "CREATE TABLE rev_child_two (parent_id BIGINT, detail VARCHAR(64))");
                JdbcUtil.executeUpdate(c, "INSERT INTO rev_parent VALUES (1)");
                JdbcUtil.executeUpdate(c, "INSERT INTO rev_parent VALUES (2)");
                JdbcUtil.executeUpdate(c, "INSERT INTO rev_child_one VALUES (1, '" + tag + "')");
                JdbcUtil.executeUpdate(c, "INSERT INTO rev_child_one VALUES (2, '" + tag + "')");
                JdbcUtil.executeUpdate(c, "INSERT INTO rev_child_two VALUES (1, '" + tag + "')");
                JdbcUtil.executeUpdate(c, "INSERT INTO rev_child_two VALUES (2, '" + tag + "')");

                JdbcUtil.executeUpdate(c, "CREATE TABLE rev_twin_parent (id BIGINT PRIMARY KEY)");
                JdbcUtil.executeUpdate(c, "CREATE TABLE rev_twin_child (primary_parent_id BIGINT, secondary_parent_id BIGINT, tag VARCHAR(64))");
                JdbcUtil.executeUpdate(c, "INSERT INTO rev_twin_parent VALUES (1)");
                JdbcUtil.executeUpdate(c, "INSERT INTO rev_twin_child VALUES (1, 1, '" + tag + "')");
            }

            final RoutingCrudRevParentDao checkedDao = JdbcUtil.createDao(RoutingCrudRevParentDao.class, dsA);
            final RoutingUncheckedCrudRevParentDao uncheckedDao = JdbcUtil.createDao(RoutingUncheckedCrudRevParentDao.class, dsA);
            final RoutingTwinParentDao checkedTwinDao = JdbcUtil.createDao(RoutingTwinParentDao.class, dsA);
            final RoutingUncheckedTwinParentDao uncheckedTwinDao = JdbcUtil.createDao(RoutingUncheckedTwinParentDao.class, dsA);

            try {
                final AtomicInteger routeCalls = new AtomicInteger();
                RoutingRevParentDao.NEXT_DS.set(() -> routeCalls.getAndIncrement() == 0 ? dsA : dsB);

                // 2a) Both loadJoinEntitiesIfAbsent(..., Class<?>, Collection<String>) overloads (checked & unchecked).
                for (final JoinEntityReadOps<RevTwinParent, ?> twinDao : List.<JoinEntityReadOps<RevTwinParent, ?>> of(checkedTwinDao, uncheckedTwinDao)) {
                    // Single entity with both properties absent -> pins once and loads both from DB A.
                    routeCalls.set(0);
                    final RevTwinParent singleAbsent = new RevTwinParent(1L);
                    twinDao.loadJoinEntitiesIfAbsent(singleAbsent, RevTwinChild.class, null);
                    assertEquals(1, routeCalls.get());
                    assertEquals("from-A", singleAbsent.getPrimaryChildren().getFirst().getTag());
                    assertEquals("from-A", singleAbsent.getSecondaryChildren().getFirst().getTag());

                    // Single entity with all properties already populated -> must NOT touch dataSource().
                    routeCalls.set(0);
                    twinDao.loadJoinEntitiesIfAbsent(singleAbsent, RevTwinChild.class, null);
                    assertEquals(0, routeCalls.get(), "already-populated single entity must not call dataSource()");

                    // Single entity with only 1 of 2 properties absent (absentPropNames.size() == 1) -> loads only the missing property without extra pin.
                    routeCalls.set(0);
                    final RevTwinParent singleOneAbsent = new RevTwinParent(1L);
                    final List<RevTwinChild> existingPrimary = List.of();
                    singleOneAbsent.setPrimaryChildren(existingPrimary);
                    twinDao.loadJoinEntitiesIfAbsent(singleOneAbsent, RevTwinChild.class, null);
                    assertEquals(1, routeCalls.get());
                    assertSame(existingPrimary, singleOneAbsent.getPrimaryChildren());
                    assertEquals("from-A", singleOneAbsent.getSecondaryChildren().getFirst().getTag());

                    // Collection with both properties absent -> pins once and loads both from DB A.
                    routeCalls.set(0);
                    final RevTwinParent colAbsent = new RevTwinParent(1L);
                    twinDao.loadJoinEntitiesIfAbsent(List.of(colAbsent), RevTwinChild.class, null);
                    assertEquals(1, routeCalls.get());
                    assertEquals("from-A", colAbsent.getPrimaryChildren().getFirst().getTag());
                    assertEquals("from-A", colAbsent.getSecondaryChildren().getFirst().getTag());

                    // Collection with all properties already populated -> must NOT touch dataSource().
                    routeCalls.set(0);
                    twinDao.loadJoinEntitiesIfAbsent(List.of(colAbsent), RevTwinChild.class, null);
                    assertEquals(0, routeCalls.get(), "already-populated collection must not call dataSource()");

                    // Collection with only 1 of 2 properties absent (absentPropNames.size() == 1).
                    routeCalls.set(0);
                    final RevTwinParent colOneAbsent = new RevTwinParent(1L);
                    final List<RevTwinChild> existingColPrimary = List.of();
                    colOneAbsent.setPrimaryChildren(existingColPrimary);
                    twinDao.loadJoinEntitiesIfAbsent(List.of(colAbsent, colOneAbsent), RevTwinChild.class, null);
                    assertEquals(1, routeCalls.get());
                    assertSame(existingColPrimary, colOneAbsent.getPrimaryChildren());
                    assertEquals("from-A", colOneAbsent.getSecondaryChildren().getFirst().getTag());

                    // Single-pass key validation: already-populated entity with null key skips key check,
                    // whereas a missing property with a null key rejects up front without touching dataSource().
                    routeCalls.set(0);
                    final RevTwinParent populatedNullKey = new RevTwinParent(null);
                    populatedNullKey.setPrimaryChildren(List.of());
                    populatedNullKey.setSecondaryChildren(List.of());
                    twinDao.loadJoinEntitiesIfAbsent(populatedNullKey, RevTwinChild.class, null);
                    twinDao.loadJoinEntitiesIfAbsent(List.of(populatedNullKey), RevTwinChild.class, null);
                    assertEquals(0, routeCalls.get());

                    final RevTwinParent missingNullKey = new RevTwinParent(null);
                    missingNullKey.setPrimaryChildren(List.of());
                    assertThrows(IllegalArgumentException.class, () -> twinDao.loadJoinEntitiesIfAbsent(missingNullKey, RevTwinChild.class, null));
                    assertThrows(IllegalArgumentException.class, () -> twinDao.loadJoinEntitiesIfAbsent(List.of(missingNullKey), RevTwinChild.class, null));
                    assertEquals(0, routeCalls.get());
                }

                // 2b) Collection overloads, JoinLoader multi-class / multi-batch loops, & parent+join reads (checked & unchecked).
                for (final CrudJoinEntityReadOps<RevParent, Long, ?> dao : List.<CrudJoinEntityReadOps<RevParent, Long, ?>> of(checkedDao, uncheckedDao)) {
                    // Collection loadJoinEntities & loadJoinEntitiesIfAbsent multi-prop
                    routeCalls.set(0);
                    final List<RevParent> loadCol = List.of(new RevParent(1L));
                    dao.loadJoinEntities(loadCol, List.of("ones", "twos"));
                    assertEquals(1, routeCalls.get());
                    assertEquals("from-A", loadCol.getFirst().getOnes().getFirst().getLabel());
                    assertEquals("from-A", loadCol.getFirst().getTwos().getFirst().getDetail());

                    routeCalls.set(0);
                    final List<RevParent> loadIfAbsentCol = List.of(new RevParent(1L));
                    dao.loadJoinEntitiesIfAbsent(loadIfAbsentCol, List.of("ones", "twos"));
                    assertEquals(1, routeCalls.get());
                    assertEquals("from-A", loadIfAbsentCol.getFirst().getOnes().getFirst().getLabel());
                    assertEquals("from-A", loadIfAbsentCol.getFirst().getTwos().getFirst().getDetail());

                    // JoinLoader.load (multi-class), loadBatches (multi-class & multi-batch), loadAllBatches (multi-batch)
                    routeCalls.set(0);
                    final RevParent jlSingle = new RevParent(1L);
                    JoinLoader.load(dao, jlSingle, List.of(RevChildOne.class, RevChildTwo.class));
                    assertEquals(1, routeCalls.get());
                    assertEquals("from-A", jlSingle.getOnes().getFirst().getLabel());
                    assertEquals("from-A", jlSingle.getTwos().getFirst().getDetail());

                    routeCalls.set(0);
                    final List<RevParent> jlBatch = List.of(new RevParent(1L), new RevParent(2L));
                    JoinLoader.loadBatches(dao, jlBatch, List.of(RevChildOne.class, RevChildTwo.class), 1);
                    assertEquals(1, routeCalls.get());
                    assertEquals("from-A", jlBatch.get(0).getOnes().getFirst().getLabel());
                    assertEquals("from-A", jlBatch.get(1).getTwos().getFirst().getDetail());

                    routeCalls.set(0);
                    final List<RevParent> jlAllBatch = List.of(new RevParent(1L), new RevParent(2L));
                    JoinLoader.loadAllBatches(dao, jlAllBatch, 1);
                    assertEquals(1, routeCalls.get());
                    assertEquals("from-A", jlAllBatch.get(0).getOnes().getFirst().getLabel());
                    assertEquals("from-A", jlAllBatch.get(1).getTwos().getFirst().getDetail());

                    // Empty inputs in JoinLoader and batchGet must never touch dataSource().
                    routeCalls.set(0);
                    JoinLoader.load(dao, null, List.of(RevChildOne.class, RevChildTwo.class));
                    JoinLoader.loadBatches(dao, List.<RevParent> of(), List.of(RevChildOne.class, RevChildTwo.class), 1);
                    JoinLoader.loadAllBatches(dao, List.<RevParent> of(), 1);
                    assertTrue(dao.batchGet(List.<Long> of(), null, RevChildOne.class, 10).isEmpty());
                    assertTrue(dao.batchGet(List.<Long> of(), null, List.<Class<?>> of(RevChildOne.class), 10).isEmpty());
                    assertTrue(dao.batchGet(List.<Long> of(), null, true, 10).isEmpty());
                    assertEquals(0, routeCalls.get(), "empty inputs must not call dataSource()");

                    // findFirst (all 3 overloads)
                    routeCalls.set(0);
                    final RevParent ff1 = dao.findFirst(null, RevChildOne.class, Filters.eq("id", 1L)).orElseThrow();
                    assertEquals(1, routeCalls.get());
                    assertEquals("from-A", ff1.getOnes().getFirst().getLabel());

                    routeCalls.set(0);
                    final RevParent ff2 = dao.findFirst(null, List.of(RevChildOne.class, RevChildTwo.class), Filters.eq("id", 1L)).orElseThrow();
                    assertEquals(1, routeCalls.get());
                    assertEquals("from-A", ff2.getOnes().getFirst().getLabel());
                    assertEquals("from-A", ff2.getTwos().getFirst().getDetail());

                    routeCalls.set(0);
                    final RevParent ff3 = dao.findFirst(null, true, Filters.eq("id", 1L)).orElseThrow();
                    assertEquals(1, routeCalls.get());
                    assertEquals("from-A", ff3.getOnes().getFirst().getLabel());
                    assertEquals("from-A", ff3.getTwos().getFirst().getDetail());

                    // findOnlyOne (all 3 overloads)
                    routeCalls.set(0);
                    final RevParent fo1 = dao.findOnlyOne(null, RevChildOne.class, Filters.eq("id", 1L)).orElseThrow();
                    assertEquals(1, routeCalls.get());
                    assertEquals("from-A", fo1.getOnes().getFirst().getLabel());

                    routeCalls.set(0);
                    final RevParent fo2 = dao.findOnlyOne(null, List.of(RevChildOne.class, RevChildTwo.class), Filters.eq("id", 1L)).orElseThrow();
                    assertEquals(1, routeCalls.get());
                    assertEquals("from-A", fo2.getTwos().getFirst().getDetail());

                    routeCalls.set(0);
                    final RevParent fo3 = dao.findOnlyOne(null, true, Filters.eq("id", 1L)).orElseThrow();
                    assertEquals(1, routeCalls.get());
                    assertEquals("from-A", fo3.getTwos().getFirst().getDetail());

                    // list (all 3 overloads)
                    routeCalls.set(0);
                    final List<RevParent> l1 = dao.list(null, RevChildOne.class, Filters.eq("id", 1L));
                    assertEquals(1, routeCalls.get());
                    assertEquals("from-A", l1.getFirst().getOnes().getFirst().getLabel());

                    routeCalls.set(0);
                    final List<RevParent> l2 = dao.list(null, List.of(RevChildOne.class, RevChildTwo.class), Filters.eq("id", 1L));
                    assertEquals(1, routeCalls.get());
                    assertEquals("from-A", l2.getFirst().getTwos().getFirst().getDetail());

                    routeCalls.set(0);
                    final List<RevParent> l3 = dao.list(null, true, Filters.eq("id", 1L));
                    assertEquals(1, routeCalls.get());
                    assertEquals("from-A", l3.getFirst().getTwos().getFirst().getDetail());

                    // getOrNull (all 5 overloads)
                    routeCalls.set(0);
                    assertEquals("from-A", dao.getOrNull(1L, RevChildOne.class).getOnes().getFirst().getLabel());
                    assertEquals(1, routeCalls.get());

                    routeCalls.set(0);
                    assertEquals("from-A", dao.getOrNull(1L, true).getTwos().getFirst().getDetail());
                    assertEquals(1, routeCalls.get());

                    routeCalls.set(0);
                    assertEquals("from-A", dao.getOrNull(1L, null, RevChildOne.class).getOnes().getFirst().getLabel());
                    assertEquals(1, routeCalls.get());

                    routeCalls.set(0);
                    assertEquals("from-A", dao.getOrNull(1L, null, List.of(RevChildOne.class, RevChildTwo.class)).getTwos().getFirst().getDetail());
                    assertEquals(1, routeCalls.get());

                    routeCalls.set(0);
                    assertEquals("from-A", dao.getOrNull(1L, null, true).getTwos().getFirst().getDetail());
                    assertEquals(1, routeCalls.get());

                    // batchGet (all 3 core 4-arg overloads)
                    routeCalls.set(0);
                    final List<RevParent> bg1 = dao.batchGet(List.of(1L, 2L), null, RevChildOne.class, 1);
                    assertEquals(1, routeCalls.get());
                    assertEquals(2, bg1.size());
                    assertEquals("from-A", bg1.get(0).getOnes().getFirst().getLabel());
                    assertEquals("from-A", bg1.get(1).getOnes().getFirst().getLabel());

                    routeCalls.set(0);
                    final List<RevParent> bg2 = dao.batchGet(List.of(1L, 2L), null, List.of(RevChildOne.class, RevChildTwo.class), 1);
                    assertEquals(1, routeCalls.get());
                    assertEquals(2, bg2.size());
                    assertEquals("from-A", bg2.get(0).getTwos().getFirst().getDetail());
                    assertEquals("from-A", bg2.get(1).getTwos().getFirst().getDetail());

                    routeCalls.set(0);
                    final List<RevParent> bg3 = dao.batchGet(List.of(1L, 2L), null, true, 1);
                    assertEquals(1, routeCalls.get());
                    assertEquals(2, bg3.size());
                    assertEquals("from-A", bg3.get(0).getTwos().getFirst().getDetail());
                    assertEquals("from-A", bg3.get(1).getTwos().getFirst().getDetail());
                }

                // Part 3: When no join loading is requested (empty joinEntityClasses or includeAllJoinEntities=false),
                // JoinEntityReadOps / CrudJoinEntityReadOps must not invoke dataSource() via JoinTasks.callPinned.
                final RoutingCrudRevParentDao noJoinMock = mock(RoutingCrudRevParentDao.class, CALLS_REAL_METHODS);
                doAnswer(inv -> {
                    throw new AssertionError("dataSource() must not be called when no join loading is requested");
                }).when(noJoinMock).dataSource();
                final RevParent stubParent = new RevParent(1L);
                final Condition id1 = Filters.eq("id", 1L);
                doReturn(Optional.of(stubParent)).when(noJoinMock).findFirst((Collection<String>) null, id1);
                doReturn(Optional.of(stubParent)).when(noJoinMock).findOnlyOne((Collection<String>) null, id1);
                doReturn(List.of(stubParent)).when(noJoinMock).list((Collection<String>) null, id1);
                doReturn(stubParent).when(noJoinMock).getOrNull(1L);
                doReturn(stubParent).when(noJoinMock).getOrNull(1L, (Collection<String>) null);
                doReturn(List.of(stubParent)).when(noJoinMock).batchGet(List.of(1L), (Collection<String>) null, 10);

                assertSame(stubParent, noJoinMock.findFirst(null, List.<Class<?>> of(), id1).orElseThrow());
                assertSame(stubParent, noJoinMock.findFirst(null, false, id1).orElseThrow());
                assertSame(stubParent, noJoinMock.findOnlyOne(null, List.<Class<?>> of(), id1).orElseThrow());
                assertSame(stubParent, noJoinMock.findOnlyOne(null, false, id1).orElseThrow());
                assertEquals(List.of(stubParent), noJoinMock.list(null, List.<Class<?>> of(), id1));
                assertEquals(List.of(stubParent), noJoinMock.list(null, false, id1));
                assertSame(stubParent, noJoinMock.getOrNull(1L, false));
                assertSame(stubParent, noJoinMock.getOrNull(1L, null, List.<Class<?>> of()));
                assertSame(stubParent, noJoinMock.getOrNull(1L, null, false));
                assertEquals(List.of(stubParent), noJoinMock.batchGet(List.of(1L), null, List.<Class<?>> of(), 10));
                assertEquals(List.of(stubParent), noJoinMock.batchGet(List.of(1L), null, false, 10));
            } finally {
                RoutingRevParentDao.NEXT_DS.set(null);
            }
        }
    }

    // --- 25. JoinEntityReadOps.loadJoinEntitiesIfAbsent(Collection, String, Collection) snapshot reuse & filtering ---

    @SuppressWarnings("unchecked")
    @Test
    public void testLoadJoinEntitiesIfAbsentReusesTheOwnerSnapshotAndFiltersMissingOwners() throws SQLException {
        final RevParentDao checked = mock(RevParentDao.class, CALLS_REAL_METHODS);
        doReturn(RevParent.class).when(checked).targetEntityClass();

        final RevParentUncheckedDao unchecked = mock(RevParentUncheckedDao.class, CALLS_REAL_METHODS);
        doReturn(RevParent.class).when(unchecked).targetEntityClass();

        for (final JoinEntityReadOps<RevParent, ?> dao : List.<JoinEntityReadOps<RevParent, ?>> of(checked, unchecked)) {
            doNothing().when(dao).loadJoinEntities(anyCollection(), eq("ones"), any());

            // 1) The snapshot retains the original owners and is reused without a second list allocation.
            final RevParent first = new RevParent(1L);
            final List<RevParent> source = new ArrayList<>(List.of(first, new RevParent(2L)));
            final List<RevParent> allAbsent = DaoUtil.snapshotJoinOwners(source);
            source.clear();
            assertSame(first, allAbsent.getFirst());
            dao.loadJoinEntitiesIfAbsent(allAbsent, "ones", List.of("label"));
            verify(dao).loadJoinEntities(same(allAbsent), eq("ones"), eq(List.of("label")));

            // 2) [present, absent, absent] -> filtered list contains [p2, p3].
            final RevParent p1 = new RevParent(1L);
            p1.setOnes(List.of());
            final RevParent p2 = new RevParent(2L);
            final RevParent p3 = new RevParent(3L);
            final List<RevParent> presentFirst = List.of(p1, p2, p3);
            dao.loadJoinEntitiesIfAbsent(presentFirst, "ones", null);
            final ArgumentCaptor<Collection<RevParent>> cap1 = ArgumentCaptor.forClass(Collection.class);
            verify(dao).loadJoinEntities(cap1.capture(), eq("ones"), isNull());
            assertNotSame(presentFirst, cap1.getValue());
            assertEquals(List.of(p2, p3), List.copyOf(cap1.getValue()));

            // 3) [absent, present, absent] -> backfills prefix [q1] and appends [q3].
            final RevParent q1 = new RevParent(10L);
            final RevParent q2 = new RevParent(20L);
            q2.setOnes(List.of());
            final RevParent q3 = new RevParent(30L);
            final List<RevParent> presentMiddle = List.of(q1, q2, q3);
            final List<String> select = List.of("parentId");
            dao.loadJoinEntitiesIfAbsent(presentMiddle, "ones", select);
            final ArgumentCaptor<Collection<RevParent>> cap2 = ArgumentCaptor.forClass(Collection.class);
            verify(dao).loadJoinEntities(cap2.capture(), eq("ones"), eq(select));
            assertNotSame(presentMiddle, cap2.getValue());
            assertEquals(List.of(q1, q3), List.copyOf(cap2.getValue()));

            // 4) Non-List LinkedHashSet with mixed present/absent -> filtered ArrayList [s1, s3].
            final RevParent s1 = new RevParent(100L);
            final RevParent s2 = new RevParent(200L);
            s2.setOnes(List.of());
            final RevParent s3 = new RevParent(300L);
            final Set<RevParent> linkedSet = new LinkedHashSet<>(List.of(s1, s2, s3));
            final List<String> selectSet = List.of("label", "parentId");
            dao.loadJoinEntitiesIfAbsent(linkedSet, "ones", selectSet);
            final ArgumentCaptor<Collection<RevParent>> cap3 = ArgumentCaptor.forClass(Collection.class);
            verify(dao).loadJoinEntities(cap3.capture(), eq("ones"), eq(selectSet));
            assertEquals(List.of(s1, s3), List.copyOf(cap3.getValue()));
        }
    }

    // --- 26. JoinEntityReadOps.snapshotJoinEntityPropNames exact-class fast path vs custom HashSet subclass ---

    @Test
    public void testSnapshotJoinEntityPropNamesExactClassFastPathVsCustomSubclass() {
        // An exact HashSet/LinkedHashSet is already duplicate-free, so it is only copied (in its iteration order), never
        // re-hashed; the copy is independent of the caller's set.
        final HashSet<String> exactHashSet = new HashSet<>(List.of("ones", "twos"));
        final List<String> hashSetOrder = List.copyOf(exactHashSet);
        final Collection<String> hashSetSnapshot = JoinEntityReadOps.snapshotJoinEntityPropNames(exactHashSet);
        assertNotSame(exactHashSet, hashSetSnapshot);
        assertEquals(hashSetOrder, List.copyOf(hashSetSnapshot));
        exactHashSet.add("threes");
        exactHashSet.remove("ones");
        assertEquals(hashSetOrder, List.copyOf(hashSetSnapshot));

        final LinkedHashSet<String> exactLinkedHashSet = new LinkedHashSet<>(List.of("twos", "ones"));
        final Collection<String> linkedSnapshot = JoinEntityReadOps.snapshotJoinEntityPropNames(exactLinkedHashSet);
        assertNotSame(exactLinkedHashSet, linkedSnapshot);
        exactLinkedHashSet.clear();
        assertEquals(List.of("twos", "ones"), List.copyOf(linkedSnapshot));

        // Anonymous subclass of HashSet is NOT exact HashSet.class and must be copied into a fresh LinkedHashSet.
        final HashSet<String> customHashSetSubclass = new HashSet<>(List.of("ones", "twos")) {
            private static final long serialVersionUID = 1L;
        };
        final Collection<String> copiedSubclass = JoinEntityReadOps.snapshotJoinEntityPropNames(customHashSetSubclass);
        assertNotSame(customHashSetSubclass, copiedSubclass);
        assertEquals(Set.of("ones", "twos"), new HashSet<>(copiedSubclass));

        // Identity-based Set holding two equal String instances must deduplicate to one element.
        final Set<String> identitySet = Collections.newSetFromMap(new IdentityHashMap<>());
        identitySet.add(new String("ones"));
        identitySet.add(new String("ones"));
        assertEquals(2, identitySet.size());
        final Collection<String> deduped = JoinEntityReadOps.snapshotJoinEntityPropNames(identitySet);
        assertEquals(List.of("ones"), new ArrayList<>(deduped));
    }

    // --- 27. deleteJoinEntities null-element validation, JoinLoader.loadBatches class mapping order, & JoinTasks.load in-tx end-to-end ---

    @Test
    @SuppressWarnings("deprecation")
    public void testDeleteJoinEntitiesNullElementValidationJoinLoaderBatchesAndInTxLoadEndToEnd() throws SQLException {
        // 1) deleteJoinEntities rejects null elements even when joinEntityPropNames is null/empty
        // across sequential, Executor, and inParallel overloads (both checked & unchecked).
        final RevParentDao checkedDel = mock(RevParentDao.class, CALLS_REAL_METHODS);
        doReturn((Executor) Runnable::run).when(checkedDel).executor();
        final RevParentUncheckedDao uncheckedDel = mock(RevParentUncheckedDao.class, CALLS_REAL_METHODS);
        doReturn((Executor) Runnable::run).when(uncheckedDel).executor();

        final List<RevParent> withNull = Arrays.asList(new RevParent(1L), null);
        for (final Collection<String> emptyNames : Arrays.<Collection<String>> asList(null, List.of())) {
            for (final JoinEntityDeleteOps<RevParent, ?> dao : List.<JoinEntityDeleteOps<RevParent, ?>> of(checkedDel, uncheckedDel)) {
                assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities(withNull, emptyNames)).getMessage().contains("entities"));
                assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities(withNull, emptyNames, Runnable::run)).getMessage()
                        .contains("entities"));
                assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities(withNull, emptyNames, false)).getMessage()
                        .contains("entities"));
                assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.deleteJoinEntities(withNull, emptyNames, true)).getMessage()
                        .contains("entities"));
            }
        }

        // 2) JoinLoader.loadBatches validates all requested classes are mapped BEFORE validating entity keys.
        final RevParentDao loaderDao = mock(RevParentDao.class, CALLS_REAL_METHODS);
        doReturn(RevParentDao.class).when(loaderDao).targetDaoInterface();
        doReturn(RevParent.class).when(loaderDao).targetEntityClass();
        doReturn("rev_parent").when(loaderDao).targetTableName();

        final List<RevParent> nullKeyParents = List.of(new RevParent(null), new RevParent(1L));
        final IllegalArgumentException batchEx = assertThrows(IllegalArgumentException.class,
                () -> JoinLoader.loadBatches(loaderDao, nullKeyParents, List.of(RevChildOne.class, String.class), 1));
        assertTrue(batchEx.getMessage().contains("No joined property of type"), batchEx.getMessage());

        // 3) JoinTasks.load in-transaction end-to-end via loadJoinEntities(..., Executor) (checked & unchecked) + Error propagation.
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:join_tasks_in_tx_e2e_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        final RevParentDao checkedTxDao = mock(RevParentDao.class, CALLS_REAL_METHODS);
        doReturn(RevParentDao.class).when(checkedTxDao).targetDaoInterface();
        doReturn(RevParent.class).when(checkedTxDao).targetEntityClass();
        doReturn("rev_parent").when(checkedTxDao).targetTableName();
        doReturn(ds).when(checkedTxDao).dataSource();

        final RevParentUncheckedDao uncheckedTxDao = mock(RevParentUncheckedDao.class, CALLS_REAL_METHODS);
        doReturn(RevParentUncheckedDao.class).when(uncheckedTxDao).targetDaoInterface();
        doReturn(RevParent.class).when(uncheckedTxDao).targetEntityClass();
        doReturn("rev_parent").when(uncheckedTxDao).targetTableName();
        doReturn(ds).when(uncheckedTxDao).dataSource();

        final Executor forbiddenExecutor = cmd -> {
            throw new AssertionError("Executor must not be used inside an active transaction");
        };

        try (SqlTransaction tx = JdbcUtil.beginTransaction(ds)) {
            final RevParent pChecked = new RevParent(1L);
            final SQLException sqlFail = new SQLException("in-tx-checked-sql");
            doThrow(sqlFail).when(checkedTxDao).loadJoinEntities(pChecked, "ones");
            assertSame(sqlFail, assertThrows(SQLException.class, () -> checkedTxDao.loadJoinEntities(pChecked, List.of("ones", "twos"), forbiddenExecutor)));
            verify(checkedTxDao, never()).loadJoinEntities(pChecked, "twos");

            // Checked Error carrying SQLException cause propagates as the exact Error instance (fail-fast).
            final RevParent pCheckedErr = new RevParent(2L);
            final AssertionError checkedErr = new AssertionError("in-tx-checked-error", sqlFail);
            doThrow(checkedErr).when(checkedTxDao).loadJoinEntities(pCheckedErr, "ones");
            assertSame(checkedErr,
                    assertThrows(AssertionError.class, () -> checkedTxDao.loadJoinEntities(pCheckedErr, List.of("ones", "twos"), forbiddenExecutor)));
            verify(checkedTxDao, never()).loadJoinEntities(pCheckedErr, "twos");

            // Unchecked Spring CannotGetJdbcConnectionException with SQLException cause translates to UncheckedSQLException (fail-fast).
            final RevParent pUnchecked = new RevParent(3L);
            final SQLException springCause = new SQLException("in-tx-spring-sql");
            doThrow(new CannotGetJdbcConnectionException("spring", springCause)).when(uncheckedTxDao).loadJoinEntities(pUnchecked, "ones");
            final UncheckedSQLException uncheckedThrown = assertThrows(UncheckedSQLException.class,
                    () -> uncheckedTxDao.loadJoinEntities(pUnchecked, List.of("ones", "twos"), forbiddenExecutor));
            assertSame(springCause, uncheckedThrown.getCause());
            verify(uncheckedTxDao, never()).loadJoinEntities(pUnchecked, "twos");

            // Unchecked Error carrying SQLException cause propagates as the exact Error instance (collection overload too).
            final List<RevParent> pUncheckedErrCol = List.of(new RevParent(4L));
            final LinkageError uncheckedErr = new LinkageError("in-tx-unchecked-error");
            doThrow(uncheckedErr).when(uncheckedTxDao).loadJoinEntities(pUncheckedErrCol, "ones");
            assertSame(uncheckedErr,
                    assertThrows(LinkageError.class, () -> uncheckedTxDao.loadJoinEntities(pUncheckedErrCol, List.of("ones", "twos"), forbiddenExecutor)));
            verify(uncheckedTxDao, never()).loadJoinEntities(pUncheckedErrCol, "twos");

            tx.rollbackIfNotCommitted();
        }
    }

    // --- 28. Outer DaoUtil.withPinnedDataSource honored by JoinTasks & JoinEntityDeleteOps without re-querying or pushing redundant frames ---

    @Test
    @SuppressWarnings("deprecation")
    public void testOuterPinnedDataSourceHonoredByJoinTasksAndDeleteInTransaction() throws Exception {
        final JdbcDataSource ds1 = new JdbcDataSource();
        ds1.setURL("jdbc:h2:mem:outer_pin_1_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        final JdbcDataSource ds2 = new JdbcDataSource();
        ds2.setURL("jdbc:h2:mem:outer_pin_2_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        final RevParentDao customDao = mock(RevParentDao.class, CALLS_REAL_METHODS);
        doReturn(RevParentDao.class).when(customDao).targetDaoInterface();
        doReturn(RevParent.class).when(customDao).targetEntityClass();
        doReturn("rev_parent").when(customDao).targetTableName();

        final AtomicInteger dsCalls = new AtomicInteger();
        doAnswer(inv -> {
            dsCalls.incrementAndGet();
            return ds2;
        }).when(customDao).dataSource();

        final Field pinTlField = DaoUtil.class.getDeclaredField("PINNED_DATA_SOURCE");
        pinTlField.setAccessible(true);
        final ThreadLocal<?> pinTl = (ThreadLocal<?>) pinTlField.get(null);

        final RevParent parent = new RevParent(1L);
        final List<RevParent> parents = List.of(parent);
        final List<DataSource> observedDs = new ArrayList<>();
        final List<Object> observedFrames = new ArrayList<>();

        doAnswer(inv -> {
            observedDs.add(DaoUtil.pinnedDataSource(customDao));
            observedFrames.add(pinTl.get());
            return 1;
        }).when(customDao).deleteJoinEntities(parent, "ones");
        doAnswer(inv -> {
            observedDs.add(DaoUtil.pinnedDataSource(customDao));
            observedFrames.add(pinTl.get());
            return 2;
        }).when(customDao).deleteJoinEntities(parent, "twos");
        doAnswer(inv -> {
            observedDs.add(DaoUtil.pinnedDataSource(customDao));
            observedFrames.add(pinTl.get());
            return 3;
        }).when(customDao).deleteJoinEntities(parents, "ones");
        doAnswer(inv -> {
            observedDs.add(DaoUtil.pinnedDataSource(customDao));
            observedFrames.add(pinTl.get());
            return 4;
        }).when(customDao).deleteJoinEntities(parents, "twos");

        final Executor forbiddenExecutor = cmd -> {
            throw new AssertionError("Executor must not be used when in a transaction");
        };

        DaoUtil.withPinnedDataSource(customDao, ds1, () -> {
            final Object outerFrame = pinTl.get();
            assertNotNull(outerFrame);

            // 1) transactionState outside a transaction honors outer pin without calling dataSource().
            final JoinTasks.TransactionState outsideTx = JoinTasks.transactionState(customDao);
            assertSame(customDao, outsideTx.dao());
            assertSame(ds1, outsideTx.dataSource());
            assertFalse(outsideTx.inTransaction());
            assertEquals(0, dsCalls.get());

            // 2) deleteInTransaction outside an active tx opens tx on ds1 without calling dataSource() or pushing a redundant frame.
            observedDs.clear();
            observedFrames.clear();
            assertEquals(3, customDao.deleteJoinEntities(parent, List.of("ones", "twos")));
            assertEquals(List.of(ds1, ds1), observedDs);
            assertEquals(2, observedFrames.size());
            assertSame(outerFrame, observedFrames.get(0));
            assertSame(outerFrame, observedFrames.get(1));
            assertEquals(0, dsCalls.get());

            // 3) Inside a transaction on ds1: transactionState, JoinTasks.load, and Executor delete overloads all honor ds1 without extra frames.
            try (SqlTransaction tx1 = JdbcUtil.beginTransaction(ds1)) {
                final JoinTasks.TransactionState insideTx = JoinTasks.transactionState(customDao);
                assertSame(ds1, insideTx.dataSource());
                assertTrue(insideTx.inTransaction());
                assertEquals(0, dsCalls.get());

                final List<String> loadedProps = new ArrayList<>();
                JoinTasks.load(customDao, List.of("ones", "twos"), forbiddenExecutor, prop -> {
                    assertSame(ds1, DaoUtil.pinnedDataSource(customDao));
                    assertSame(outerFrame, pinTl.get());
                    loadedProps.add(prop);
                });
                assertEquals(List.of("ones", "twos"), loadedProps);
                assertEquals(0, dsCalls.get());

                observedDs.clear();
                observedFrames.clear();
                assertEquals(1, customDao.deleteJoinEntities(parent, List.of("ones"), forbiddenExecutor));
                assertEquals(3, customDao.deleteJoinEntities(parent, List.of("ones", "twos"), forbiddenExecutor));
                assertEquals(3, customDao.deleteJoinEntities(parents, List.of("ones"), forbiddenExecutor));
                assertEquals(7, customDao.deleteJoinEntities(parents, List.of("ones", "twos"), forbiddenExecutor));
                assertEquals(6, observedDs.size());
                for (int i = 0; i < observedDs.size(); i++) {
                    assertSame(ds1, observedDs.get(i));
                    assertSame(outerFrame, observedFrames.get(i));
                }
                assertEquals(0, dsCalls.get());

                tx1.rollbackIfNotCommitted();
            }

            return null;
        });

        assertEquals(0, dsCalls.get(), "outer pin must prevent any call to customDao.dataSource()");
        assertNull(DaoUtil.pinnedDataSource(customDao));
        assertNull(pinTl.get());
    }

    // --- 29. JoinEntityReadOps.stream(...) all 3 overloads pin dynamically routed DataSource across cursor + batches without ThreadLocal leak ---

    @Test
    public void testJoinEntityReadOpsStreamAllOverloadsPinRoutedDataSourceAcrossBatchesWithoutLeak() throws Exception {
        final JdbcDataSource dsA = new JdbcDataSource();
        dsA.setURL("jdbc:h2:mem:stream_pin_a_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        final JdbcDataSource dsB = new JdbcDataSource();
        dsB.setURL("jdbc:h2:mem:stream_pin_b_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        final int totalRows = JdbcUtil.DEFAULT_BATCH_SIZE + 5; // spans 2 batches (200 + 5)

        try (Connection connA = dsA.getConnection();
             Connection connB = dsB.getConnection()) {
            for (final Connection c : List.of(connA, connB)) {
                JdbcUtil.executeUpdate(c, "CREATE TABLE rev_parent (id BIGINT PRIMARY KEY)");
                JdbcUtil.executeUpdate(c, "CREATE TABLE rev_child_one (parent_id BIGINT, label VARCHAR(64))");
                JdbcUtil.executeUpdate(c, "CREATE TABLE rev_child_two (parent_id BIGINT, detail VARCHAR(64))");
            }

            // Populate DB A with 205 parent rows and 'from-A' children.
            try (PreparedStatement psParent = connA.prepareStatement("INSERT INTO rev_parent VALUES (?)");
                 PreparedStatement psOne = connA.prepareStatement("INSERT INTO rev_child_one VALUES (?, 'from-A')");
                 PreparedStatement psTwo = connA.prepareStatement("INSERT INTO rev_child_two VALUES (?, 'from-A')")) {
                for (long i = 1; i <= totalRows; i++) {
                    psParent.setLong(1, i);
                    psParent.addBatch();
                    psOne.setLong(1, i);
                    psOne.addBatch();
                    psTwo.setLong(1, i);
                    psTwo.addBatch();
                }
                psParent.executeBatch();
                psOne.executeBatch();
                psTwo.executeBatch();
            }

            // Populate DB B with distinct parent rows plus 'from-B' children for overlapping IDs (1 & 205) so any
            // misrouted parent query or batch join query would immediately surface 'from-B' or wrong row count.
            JdbcUtil.executeUpdate(connB, "INSERT INTO rev_parent VALUES (9001)");
            JdbcUtil.executeUpdate(connB, "INSERT INTO rev_parent VALUES (9002)");
            JdbcUtil.executeUpdate(connB, "INSERT INTO rev_child_one VALUES (1, 'from-B')");
            JdbcUtil.executeUpdate(connB, "INSERT INTO rev_child_one VALUES (" + totalRows + ", 'from-B')");
            JdbcUtil.executeUpdate(connB, "INSERT INTO rev_child_two VALUES (1, 'from-B')");
            JdbcUtil.executeUpdate(connB, "INSERT INTO rev_child_two VALUES (" + totalRows + ", 'from-B')");

            final RoutingCrudRevParentDao checkedDao = JdbcUtil.createDao(RoutingCrudRevParentDao.class, dsA);
            final RoutingUncheckedCrudRevParentDao uncheckedDao = JdbcUtil.createDao(RoutingUncheckedCrudRevParentDao.class, dsA);

            final Field pinTlField = DaoUtil.class.getDeclaredField("PINNED_DATA_SOURCE");
            pinTlField.setAccessible(true);
            final ThreadLocal<?> pinTl = (ThreadLocal<?>) pinTlField.get(null);

            try {
                final AtomicInteger routeCalls = new AtomicInteger();

                for (final JoinEntityHelper<RevParent, ?> dao : List.<JoinEntityHelper<RevParent, ?>> of(checkedDao, uncheckedDao)) {
                    final DaoBase<?, ?> daoBase = (DaoBase<?, ?>) dao;
                    RoutingRevParentDao.NEXT_DS.set(() -> routeCalls.getAndIncrement() == 0 ? dsA : dsB);

                    // 1) stream(selectPropNames, Class, cond)
                    routeCalls.set(0);
                    final List<RevParent> s1 = new ArrayList<>();
                    try (Stream<RevParent> stream = dao.stream(null, RevChildOne.class, Filters.alwaysTrue())) {
                        assertEquals(0, routeCalls.get(), "stream creation must remain lazy");
                        assertNull(DaoUtil.pinnedDataSource(daoBase));
                        stream.forEach(p -> {
                            assertNull(DaoUtil.pinnedDataSource(daoBase), "ThreadLocal pin must not remain set across yields");
                            s1.add(p);
                        });
                    }
                    assertEquals(1, routeCalls.get(), "dataSource() must be resolved only once across cursor open and all batches");
                    assertEquals(totalRows, s1.size());
                    assertEquals("from-A", s1.getFirst().getOnes().getFirst().getLabel());
                    assertEquals("from-A", s1.getLast().getOnes().getFirst().getLabel());
                    assertNull(pinTl.get());

                    // 2) stream(selectPropNames, Collection<Class<?>>, cond)
                    routeCalls.set(0);
                    final List<RevParent> s2 = new ArrayList<>();
                    try (Stream<RevParent> stream = dao.stream(null, List.of(RevChildOne.class, RevChildTwo.class), Filters.alwaysTrue())) {
                        assertEquals(0, routeCalls.get());
                        stream.forEach(p -> {
                            assertNull(DaoUtil.pinnedDataSource(daoBase));
                            s2.add(p);
                        });
                    }
                    assertEquals(1, routeCalls.get());
                    assertEquals(totalRows, s2.size());
                    assertEquals("from-A", s2.getFirst().getOnes().getFirst().getLabel());
                    assertEquals("from-A", s2.getLast().getTwos().getFirst().getDetail());
                    assertNull(pinTl.get());

                    // 3) stream(selectPropNames, boolean includeAllJoinEntities, cond)
                    routeCalls.set(0);
                    final List<RevParent> s3 = new ArrayList<>();
                    try (Stream<RevParent> stream = dao.stream(null, true, Filters.alwaysTrue())) {
                        assertEquals(0, routeCalls.get());
                        stream.forEach(p -> {
                            assertNull(DaoUtil.pinnedDataSource(daoBase));
                            s3.add(p);
                        });
                    }
                    assertEquals(1, routeCalls.get());
                    assertEquals(totalRows, s3.size());
                    assertEquals("from-A", s3.getFirst().getOnes().getFirst().getLabel());
                    assertEquals("from-A", s3.getLast().getTwos().getFirst().getDetail());
                    assertNull(pinTl.get());

                    // 4) Closing an unconsumed stream never resolves dataSource() and leaves no ThreadLocal pin.
                    routeCalls.set(0);
                    try (Stream<RevParent> unconsumed = dao.stream(null, RevChildOne.class, Filters.alwaysTrue())) {
                        assertEquals(0, routeCalls.get());
                    }
                    assertEquals(0, routeCalls.get());
                    assertNull(pinTl.get());

                    // 5) Under an active outer pin, stream honors the outer pin without calling dataSource() and keeps it intact.
                    routeCalls.set(0);
                    RoutingRevParentDao.NEXT_DS.set(() -> {
                        routeCalls.incrementAndGet();
                        return dsB;
                    });
                    DaoUtil.withPinnedDataSource(daoBase, dsA, () -> {
                        final List<RevParent> pinnedOut = new ArrayList<>();
                        try (Stream<RevParent> stream = dao.stream(null, RevChildOne.class, Filters.alwaysTrue())) {
                            stream.forEach(p -> {
                                assertSame(dsA, DaoUtil.pinnedDataSource(daoBase));
                                pinnedOut.add(p);
                            });
                        }
                        assertEquals(totalRows, pinnedOut.size());
                        assertEquals("from-A", pinnedOut.getLast().getOnes().getFirst().getLabel());
                        assertSame(dsA, DaoUtil.pinnedDataSource(daoBase));
                        return null;
                    });
                    assertEquals(0, routeCalls.get());
                    assertNull(pinTl.get());
                }
            } finally {
                RoutingRevParentDao.NEXT_DS.set(null);
            }
        }
    }

    @Test
    public void testParentStreamFactoryUsesTheRouteAtFirstTraversal() throws SQLException {
        final JdbcDataSource dsA = new JdbcDataSource();
        dsA.setURL("jdbc:h2:mem:parent_factory_a_" + System.nanoTime());
        final JdbcDataSource dsB = new JdbcDataSource();
        dsB.setURL("jdbc:h2:mem:parent_factory_b_" + System.nanoTime());

        try (Connection a = dsA.getConnection();
             Connection b = dsB.getConnection()) {
            for (final Connection conn : List.of(a, b)) {
                JdbcUtil.executeUpdate(conn, "CREATE TABLE rev_parent (id BIGINT PRIMARY KEY)");
                JdbcUtil.executeUpdate(conn, "INSERT INTO rev_parent VALUES (" + (conn == a ? 1 : 2) + ")");
                JdbcUtil.executeUpdate(conn, "CREATE TABLE rev_child_one (parent_id BIGINT, label VARCHAR(64))");
                JdbcUtil.executeUpdate(conn, "CREATE TABLE rev_child_two (parent_id BIGINT, detail VARCHAR(64))");
            }
            JdbcUtil.executeUpdate(b, "INSERT INTO rev_child_one VALUES (1, 'wrong-parent'), (2, 'from-B')");
            JdbcUtil.executeUpdate(b, "INSERT INTO rev_child_two VALUES (2, 'from-B')");

            final CapturingRoutingRevParentDao dao = JdbcUtil.createDao(CapturingRoutingRevParentDao.class, dsA);
            final AtomicInteger routeCalls = new AtomicInteger();
            RoutingRevParentDao.NEXT_DS.set(() -> dsA);
            final List<String> selection = new ArrayList<>(List.of("id"));
            try (Stream<RevParent> one = dao.stream(selection, RevChildOne.class, Filters.alwaysTrue());
                 Stream<RevParent> many = dao.stream(selection, List.of(RevChildOne.class, RevChildTwo.class), Filters.alwaysTrue());
                 Stream<RevParent> all = dao.stream(selection, true, Filters.alwaysTrue())) {
                selection.add("missing_column");
                RoutingRevParentDao.NEXT_DS.set(() -> {
                    routeCalls.incrementAndGet();
                    return dsB;
                });
                for (final Stream<RevParent> stream : List.of(one, many, all)) {
                    final RevParent row = stream.toList().getFirst();
                    assertEquals(2L, row.getId());
                    assertEquals("from-B", row.getOnes().getFirst().getLabel());
                    if (stream != one) {
                        assertEquals("from-B", row.getTwos().getFirst().getDetail());
                    }
                    assertNull(DaoUtil.pinnedDataSource(dao));
                }
                assertEquals(3, routeCalls.get());
            } finally {
                RoutingRevParentDao.NEXT_DS.set(null);
            }
        }
    }

    @Test
    public void testLazyParentPagesStayOnTheInitialRouteWhenTheConsumerChangesIt() throws SQLException {
        final JdbcDataSource dsA = new JdbcDataSource();
        dsA.setURL("jdbc:h2:mem:parent_pages_a_" + System.nanoTime());
        final JdbcDataSource dsB = new JdbcDataSource();
        dsB.setURL("jdbc:h2:mem:parent_pages_b_" + System.nanoTime());
        final long lastId = JdbcUtil.DEFAULT_BATCH_SIZE + 1L;

        try (Connection connA = dsA.getConnection();
             Connection connB = dsB.getConnection()) {
            for (final Connection conn : List.of(connA, connB)) {
                JdbcUtil.executeUpdate(conn, "CREATE TABLE rev_parent (id BIGINT PRIMARY KEY)");
                JdbcUtil.executeUpdate(conn, "INSERT INTO rev_parent SELECT X FROM SYSTEM_RANGE(1, " + JdbcUtil.DEFAULT_BATCH_SIZE + ")");
                JdbcUtil.executeUpdate(conn, "INSERT INTO rev_parent VALUES (" + (conn == connA ? lastId : lastId + 1) + ")");
                JdbcUtil.executeUpdate(conn, "CREATE TABLE rev_child_one (parent_id BIGINT, label VARCHAR(64))");
                JdbcUtil.executeUpdate(conn,
                        "INSERT INTO rev_child_one SELECT X, '" + (conn == connA ? "from-A" : "from-B") + "' FROM SYSTEM_RANGE(1, " + (lastId + 1) + ")");
            }

            final PagedRoutingRevParentDao dao = JdbcUtil.createDao(PagedRoutingRevParentDao.class, dsA);
            RoutingRevParentDao.NEXT_DS.set(() -> dsA);
            try (Stream<RevParent> stream = dao.stream(null, RevChildOne.class, Filters.alwaysTrue())) {
                final Iterator<RevParent> rows = Stream.iteratorWithoutCloseWarning(stream);
                for (long id = 1; id < lastId; id++) {
                    assertEquals(id, rows.next().getId());
                }
                assertNull(DaoUtil.pinnedDataSource(dao));
                RoutingRevParentDao.NEXT_DS.set(() -> dsB);
                assertTrue(rows.hasNext());
                final RevParent last = rows.next();
                assertEquals(lastId, last.getId());
                assertEquals("from-A", last.getOnes().getFirst().getLabel());
                assertFalse(rows.hasNext());
                assertNull(DaoUtil.pinnedDataSource(dao));
            } finally {
                RoutingRevParentDao.NEXT_DS.set(null);
            }
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void pinnedStreamsCloseParentsAndRestoreTheRouteOnShortReadsAndFailures() throws SQLException {
        final RevParentDao dao = mock(RevParentDao.class);
        final Condition cond = Filters.alwaysTrue();
        final RevParent row = new RevParent(1L);
        for (final DataSource ds : Arrays.asList(new JdbcDataSource(), null)) {
            doReturn(ds).when(dao).dataSource();
            final AtomicInteger closes = new AtomicInteger();
            for (final boolean fail : List.of(false, true)) {
                final Stream<RevParent> parent = Stream.of(row, row).onClose(closes::incrementAndGet);
                doReturn(parent).when(dao).stream((Collection<String>) null, cond);
                final SQLException failure = new SQLException("load failed");
                try (Stream<RevParent> joined = JoinTasks.streamPinned(dao, null, cond, batch -> {
                    assertSame(ds, DaoUtil.pinnedDataSource(dao));
                    if (fail) {
                        throw failure;
                    }
                })) {
                    if (fail) {
                        assertSame(failure, assertThrows(UncheckedSQLException.class, joined::toList).getCause());
                    } else {
                        assertSame(row, joined.first().get());
                    }
                }
                assertNull(DaoUtil.pinnedDataSource(dao));
                assertEquals(fail ? 2 : 1, closes.get());
            }

            final Stream<RevParent> broken = mock(Stream.class);
            final IllegalStateException split = new IllegalStateException("split failed");
            doThrow(split).when(broken).split(JdbcUtil.DEFAULT_BATCH_SIZE);
            doReturn(broken).when(dao).stream((Collection<String>) null, cond);
            try (Stream<RevParent> joined = JoinTasks.streamPinned(dao, null, cond, batch -> {
            })) {
                assertSame(split, assertThrows(IllegalStateException.class, joined::toList));
            }
            verify(broken).close();
            assertNull(DaoUtil.pinnedDataSource(dao));
        }
    }

    // --- 30. Parallel JoinTasks.load & JoinTasks.delete (outside a transaction) pin resolved DataSource on worker threads ---

    @Test
    @SuppressWarnings("deprecation")
    public void testParallelJoinTasksLoadAndDeleteOutsideTransactionPinDataSourceOnWorkers() throws Exception {
        final JdbcDataSource dsA = new JdbcDataSource();
        dsA.setURL("jdbc:h2:mem:parallel_pin_a_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        final JdbcDataSource dsB = new JdbcDataSource();
        dsB.setURL("jdbc:h2:mem:parallel_pin_b_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        try (Connection connA = dsA.getConnection();
             Connection connB = dsB.getConnection()) {
            for (final Connection c : List.of(connA, connB)) {
                final String tag = c == connA ? "from-A" : "from-B";
                JdbcUtil.executeUpdate(c, "CREATE TABLE rev_parent (id BIGINT PRIMARY KEY)");
                JdbcUtil.executeUpdate(c, "CREATE TABLE rev_child_one (parent_id BIGINT, label VARCHAR(64))");
                JdbcUtil.executeUpdate(c, "CREATE TABLE rev_child_two (parent_id BIGINT, detail VARCHAR(64))");
                JdbcUtil.executeUpdate(c, "INSERT INTO rev_parent VALUES (1)");
                JdbcUtil.executeUpdate(c, "INSERT INTO rev_child_one VALUES (1, '" + tag + "')");
                JdbcUtil.executeUpdate(c, "INSERT INTO rev_child_two VALUES (1, '" + tag + "')");
            }

            final RoutingCrudRevParentDao checkedDao = JdbcUtil.createDao(RoutingCrudRevParentDao.class, dsA);
            final RoutingUncheckedCrudRevParentDao uncheckedDao = JdbcUtil.createDao(RoutingUncheckedCrudRevParentDao.class, dsA);

            final Field pinTlField = DaoUtil.class.getDeclaredField("PINNED_DATA_SOURCE");
            pinTlField.setAccessible(true);
            final ThreadLocal<?> pinTl = (ThreadLocal<?>) pinTlField.get(null);

            final ExecutorService pool = Executors.newFixedThreadPool(2);
            final ExecutorService singleWorker = Executors.newSingleThreadExecutor();
            final Thread callerThread = Thread.currentThread();

            try {
                final AtomicInteger routeCalls = new AtomicInteger();

                // 1) Direct JoinTasks.load and JoinTasks.delete on a worker thread:
                // verify worker != caller, worker sees dsA pinned, dataSource() resolved once, and worker ThreadLocal is cleared afterward.
                for (final JoinEntityHelper<RevParent, ?> dao : List.<JoinEntityHelper<RevParent, ?>> of(checkedDao, uncheckedDao)) {
                    final DaoBase<?, ?> daoBase = (DaoBase<?, ?>) dao;
                    RoutingRevParentDao.NEXT_DS.set(() -> routeCalls.getAndIncrement() == 0 ? dsA : dsB);

                    routeCalls.set(0);
                    final List<DataSource> loadWorkerDs = Collections.synchronizedList(new ArrayList<>());
                    JoinTasks.load(dao, List.of("ones", "twos"), singleWorker, prop -> {
                        assertNotSame(callerThread, Thread.currentThread());
                        loadWorkerDs.add(DaoUtil.pinnedDataSource(daoBase));
                    });
                    assertEquals(1, routeCalls.get());
                    assertEquals(List.of(dsA, dsA), loadWorkerDs);
                    assertNull(singleWorker.submit(() -> pinTl.get()).get(5, TimeUnit.SECONDS), "worker ThreadLocal must be cleared after JoinTasks.load");

                    routeCalls.set(0);
                    final List<DataSource> deleteWorkerDs = Collections.synchronizedList(new ArrayList<>());
                    final int deleted = JoinTasks.delete(dao, JoinTasks.transactionState(dao), List.of("ones", "twos"), singleWorker, prop -> {
                        assertNotSame(callerThread, Thread.currentThread());
                        deleteWorkerDs.add(DaoUtil.pinnedDataSource(daoBase));
                        return 1;
                    });
                    assertEquals(2, deleted);
                    assertEquals(1, routeCalls.get());
                    assertEquals(List.of(dsA, dsA), deleteWorkerDs);
                    assertNull(singleWorker.submit(() -> pinTl.get()).get(5, TimeUnit.SECONDS), "worker ThreadLocal must be cleared after JoinTasks.delete");

                    // Under an active calling-thread pin, worker threads inherit dsA without calling dataSource().
                    routeCalls.set(0);
                    RoutingRevParentDao.NEXT_DS.set(() -> {
                        routeCalls.incrementAndGet();
                        return dsB;
                    });
                    DaoUtil.withPinnedDataSource(daoBase, dsA, () -> {
                        final List<DataSource> inheritedLoadDs = Collections.synchronizedList(new ArrayList<>());
                        JoinTasks.load(dao, List.of("ones", "twos"), singleWorker, prop -> inheritedLoadDs.add(DaoUtil.pinnedDataSource(daoBase)));
                        assertEquals(List.of(dsA, dsA), inheritedLoadDs);

                        final List<DataSource> inheritedDeleteDs = Collections.synchronizedList(new ArrayList<>());
                        assertEquals(2, JoinTasks.delete(dao, JoinTasks.transactionState(dao), List.of("ones", "twos"), singleWorker, prop -> {
                            inheritedDeleteDs.add(DaoUtil.pinnedDataSource(daoBase));
                            return 1;
                        }));
                        assertEquals(List.of(dsA, dsA), inheritedDeleteDs);
                        assertEquals(1, JoinTasks.delete(dao, JoinTasks.transactionState(dao), List.of("ones"), Runnable::run, prop -> {
                            assertSame(dsA, DaoUtil.pinnedDataSource(daoBase));
                            return 1;
                        }));
                        assertSame(dsA, DaoUtil.pinnedDataSource(daoBase));
                        final IllegalStateException failed = new IllegalStateException("worker failed");
                        assertSame(failed, assertThrows(IllegalStateException.class,
                                () -> JoinTasks.delete(dao, JoinTasks.transactionState(dao), List.of("ones"), singleWorker, prop -> {
                                    assertSame(dsA, DaoUtil.pinnedDataSource(daoBase));
                                    throw failed;
                                })));
                        return null;
                    });
                    assertEquals(0, routeCalls.get());
                    assertNull(singleWorker.submit(() -> pinTl.get()).get(5, TimeUnit.SECONDS));
                }

                // 2) End-to-end parallel loadJoinEntities & deleteJoinEntities against H2 DB A vs DB B (outside a transaction).
                for (final JoinEntityHelper<RevParent, ?> dao : List.<JoinEntityHelper<RevParent, ?>> of(checkedDao, uncheckedDao)) {
                    RoutingRevParentDao.NEXT_DS.set(() -> routeCalls.getAndIncrement() == 0 ? dsA : dsB);

                    // Ensure DB A has fresh rows for each DAO iteration.
                    JdbcUtil.executeUpdate(connA, "DELETE FROM rev_child_one");
                    JdbcUtil.executeUpdate(connA, "DELETE FROM rev_child_two");
                    JdbcUtil.executeUpdate(connA, "INSERT INTO rev_child_one VALUES (1, 'from-A')");
                    JdbcUtil.executeUpdate(connA, "INSERT INTO rev_child_two VALUES (1, 'from-A')");

                    routeCalls.set(0);
                    final RevParent p = new RevParent(1L);
                    dao.loadJoinEntities(p, List.of("ones", "twos"), pool);
                    assertEquals(1, routeCalls.get());
                    assertEquals("from-A", p.getOnes().getFirst().getLabel());
                    assertEquals("from-A", p.getTwos().getFirst().getDetail());

                    routeCalls.set(0);
                    assertEquals(2, dao.deleteJoinEntities(p, List.of("ones", "twos"), pool));
                    assertEquals(1, routeCalls.get());
                    JdbcUtil.executeUpdate(connA, "INSERT INTO rev_child_one VALUES (1, 'from-A')");
                    JdbcUtil.executeUpdate(connA, "INSERT INTO rev_child_two VALUES (1, 'from-A')");
                    routeCalls.set(0);
                    assertEquals(2, dao.deleteJoinEntities(List.of(p), List.of("ones", "twos"), pool));
                    assertEquals(1, routeCalls.get());
                    assertEquals(0, JdbcUtil.prepareQuery(connA, "SELECT COUNT(*) FROM rev_child_one").queryForInt().orElseZero());
                    assertEquals(0, JdbcUtil.prepareQuery(connA, "SELECT COUNT(*) FROM rev_child_two").queryForInt().orElseZero());
                    assertEquals(1, JdbcUtil.prepareQuery(connB, "SELECT COUNT(*) FROM rev_child_one").queryForInt().orElseZero(),
                            "DB B must remain untouched");
                    assertEquals(1, JdbcUtil.prepareQuery(connB, "SELECT COUNT(*) FROM rev_child_two").queryForInt().orElseZero(),
                            "DB B must remain untouched");
                }
            } finally {
                RoutingRevParentDao.NEXT_DS.set(null);
                pool.shutdownNow();
                singleWorker.shutdownNow();
            }
        }
    }
}
