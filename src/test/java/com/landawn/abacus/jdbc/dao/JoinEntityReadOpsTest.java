package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.sql.SQLException;
import java.util.AbstractList;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.function.Executable;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.mockito.ArgumentMatchers;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.LazyEvaluation;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.jdbc.JoinInfo;
import com.landawn.abacus.jdbc.Propagation;
import com.landawn.abacus.jdbc.annotation.Transactional;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.N;
import com.landawn.abacus.util.stream.Stream;
import com.landawn.abacus.util.u.Optional;

/**
 * Unit tests for {@link JoinEntityReadOps} and {@link UncheckedJoinEntityReadOps} ordered by
 * production method groups: query lookups ({@code findFirst}/{@code findOnlyOne}/{@code list}/{@code get}),
 * {@code stream}, {@code loadJoinEntities}, {@code loadAllJoinEntities}/{@code deleteAllJoinEntities} null-element
 * validation, and {@code loadJoinEntitiesIfAbsent} (absent-owner filtering and property-name resolution).
 */
@SuppressWarnings("deprecation")
class JoinEntityReadOpsTest extends TestBase {

    // ---- Shared fixtures ----

    private static final Executor DIRECT = Runnable::run;
    private static final List<String> SELECTION = List.of("name");
    private static final Condition COND = mock(Condition.class);
    private static final Condition ID_COND = Filters.eq("id", 1L);
    private static final ThreadLocal<Supplier<DataSource>> ROUTE = new ThreadLocal<>();

    // Invalid join metadata fixtures
    interface CheckedMetaDao extends CrudDao<MetaEntity, Long, CheckedMetaDao>, CrudJoinEntityHelper<MetaEntity, Long, CheckedMetaDao> {
    }

    interface UncheckedMetaDao extends UncheckedCrudDao<MetaEntity, Long, UncheckedMetaDao>, UncheckedCrudJoinEntityHelper<MetaEntity, Long, UncheckedMetaDao> {
    }

    static final class MetaEntity {
    }

    // Eager multi-class validation fixtures (two join keys: id -> orders, addressId -> address)
    @Table("val_addr_user")
    public static final class ValAddrUser {
        @Id
        private Long id;
        private Long addressId;

        @JoinedBy("id=ValOrder.userId")
        private List<ValOrder> orders;
        @JoinedBy("addressId=ValAddress.id")
        private ValAddress address;

        public ValAddrUser() {
        }

        public ValAddrUser(final Long id, final Long addressId) {
            this.id = id;
            this.addressId = addressId;
        }

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public Long getAddressId() {
            return addressId;
        }

        public void setAddressId(final Long addressId) {
            this.addressId = addressId;
        }

        public List<ValOrder> getOrders() {
            return orders;
        }

        public void setOrders(final List<ValOrder> orders) {
            this.orders = orders;
        }

        public ValAddress getAddress() {
            return address;
        }

        public void setAddress(final ValAddress address) {
            this.address = address;
        }
    }

    @Table("val_order")
    public static final class ValOrder {
        @Id
        private Long id;
        private Long userId;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public Long getUserId() {
            return userId;
        }

        public void setUserId(final Long userId) {
            this.userId = userId;
        }
    }

    @Table("val_address")
    public static final class ValAddress {
        @Id
        private Long id;
        private String street;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getStreet() {
            return street;
        }

        public void setStreet(final String street) {
            this.street = street;
        }
    }

    interface CheckedValAddrUserDao extends CrudDao<ValAddrUser, Long, CheckedValAddrUserDao>, CrudJoinEntityHelper<ValAddrUser, Long, CheckedValAddrUserDao> {
    }

    interface UncheckedValAddrUserDao
            extends UncheckedCrudDao<ValAddrUser, Long, UncheckedValAddrUserDao>, UncheckedCrudJoinEntityHelper<ValAddrUser, Long, UncheckedValAddrUserDao> {
    }

    private static final List<Class<?>> BOTH_VAL_CLASSES = List.of(ValOrder.class, ValAddress.class);

    // Stream snapshot & routed stream fixtures
    interface CheckedStreamUserDao extends Dao<StreamUser, CheckedStreamUserDao>, JoinEntityHelper<StreamUser, CheckedStreamUserDao> {
    }

    interface UncheckedStreamUserDao extends UncheckedDao<StreamUser, UncheckedStreamUserDao>, UncheckedJoinEntityHelper<StreamUser, UncheckedStreamUserDao> {
    }

    public static class StreamUser {
        private int id;

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }
    }

    @Table(name = "stream_parent")
    public static final class StreamParent {
        @Id
        public long id;
        @JoinedBy("id=parentId")
        public List<StreamChild> children;
    }

    @Table(name = "stream_child")
    public static final class StreamChild {
        @Id
        public long id;
        public long parentId;
    }

    public interface RoutedStreamDao extends Dao<StreamParent, RoutedStreamDao>, JoinEntityHelper<StreamParent, RoutedStreamDao> {
        @Override
        default DataSource dataSource() {
            return ROUTE.get().get();
        }

        @Override
        @Transactional(propagation = Propagation.MANDATORY)
        Stream<StreamParent> stream(Collection<String> names, boolean all, Condition condition);
    }

    // No-@JoinedBy entity fixtures (for loadAll / loadAllIfAbsent / deleteAll null-element checks)
    interface PlainJoinDao extends Dao<PlainEntity, PlainJoinDao>, JoinEntityHelper<PlainEntity, PlainJoinDao> {
    }

    interface PlainUncheckedJoinDao extends UncheckedDao<PlainEntity, PlainUncheckedJoinDao>, UncheckedJoinEntityHelper<PlainEntity, PlainUncheckedJoinDao> {
    }

    public static final class PlainEntity {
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

    // Absent-owners fixtures
    interface CheckedOwnerDao extends Dao<Owner, CheckedOwnerDao>, JoinEntityHelper<Owner, CheckedOwnerDao> {
    }

    interface UncheckedOwnerDao extends UncheckedDao<Owner, UncheckedOwnerDao>, UncheckedJoinEntityHelper<Owner, UncheckedOwnerDao> {
    }

    public static final class Owner {
        private Long id;
        @JoinedBy("id=ownerId")
        private List<Item> items;
        @JoinedBy("id=ownerId")
        private List<Note> notes;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public List<Item> getItems() {
            return items;
        }

        public void setItems(final List<Item> items) {
            this.items = items;
        }

        public List<Note> getNotes() {
            return notes;
        }

        public void setNotes(final List<Note> notes) {
            this.notes = notes;
        }
    }

    public static final class Item {
        private Long ownerId;

        public Long getOwnerId() {
            return ownerId;
        }

        public void setOwnerId(final Long ownerId) {
            this.ownerId = ownerId;
        }
    }

    public static final class Note {
        private Long ownerId;

        public Long getOwnerId() {
            return ownerId;
        }

        public void setOwnerId(final Long ownerId) {
            this.ownerId = ownerId;
        }
    }

    private record Load(List<Owner> owners, String name) {
    }

    // Property-name resolution fixtures (base class vs subclass)
    interface CheckedBaseUserDao extends Dao<BaseUser, CheckedBaseUserDao>, JoinEntityHelper<BaseUser, CheckedBaseUserDao> {
    }

    interface UncheckedBaseUserDao extends UncheckedDao<BaseUser, UncheckedBaseUserDao>, UncheckedJoinEntityHelper<BaseUser, UncheckedBaseUserDao> {
    }

    public static class BaseUser {
        private int id;
        private Object orders;

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }

        public Object getOrders() {
            return orders;
        }

        public void setOrders(final Object orders) {
            this.orders = orders;
        }
    }

    public static class SubUser extends BaseUser {
        private Object subOnly;

        public Object getSubOnly() {
            return subOnly;
        }

        public void setSubOnly(final Object subOnly) {
            this.subOnly = subOnly;
        }
    }

    // ---- findFirst / findOnlyOne / list / get: invalid join metadata & eager validation ----

    private static MockedStatic<JoinInfo> invalidJoinMetadata(final IllegalArgumentException invalid) {
        final MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class);
        joinInfo.when(
                () -> JoinInfo.getJoinEntityPropNamesByType(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any()))
                .thenThrow(invalid);
        joinInfo.when(() -> JoinInfo.getEntityJoinInfo(ArgumentMatchers.any(), ArgumentMatchers.any(), ArgumentMatchers.any())).thenThrow(invalid);
        return joinInfo;
    }

    private static void assertRejected(final IllegalArgumentException invalid, final Executable call) {
        assertSame(invalid, assertThrows(IllegalArgumentException.class, call));
    }

    @ParameterizedTest(name = "unchecked={0}")
    @ValueSource(booleans = { false, true })
    void explicitSelectionRejectsInvalidJoinMetadataBeforeQuery(final boolean unchecked) throws SQLException {
        final CrudJoinEntityReadOps<MetaEntity, Long, ?> dao = unchecked ? mock(UncheckedMetaDao.class, CALLS_REAL_METHODS)
                : mock(CheckedMetaDao.class, CALLS_REAL_METHODS);
        final Condition cond = mock(Condition.class);
        final IllegalArgumentException invalid = new IllegalArgumentException("invalid join metadata");
        final List<Class<?>> classes = List.of(String.class);

        try (MockedStatic<JoinInfo> joinInfo = invalidJoinMetadata(invalid)) {
            assertRejected(invalid, () -> dao.findFirst(SELECTION, String.class, cond));
            assertRejected(invalid, () -> dao.findFirst(SELECTION, classes, cond));
            assertRejected(invalid, () -> dao.findFirst(SELECTION, true, cond));
            assertRejected(invalid, () -> dao.findOnlyOne(SELECTION, String.class, cond));
            assertRejected(invalid, () -> dao.findOnlyOne(SELECTION, classes, cond));
            assertRejected(invalid, () -> dao.findOnlyOne(SELECTION, true, cond));
            assertRejected(invalid, () -> dao.list(SELECTION, String.class, cond));
            assertRejected(invalid, () -> dao.list(SELECTION, classes, cond));
            assertRejected(invalid, () -> dao.list(SELECTION, true, cond));
            assertRejected(invalid, () -> dao.get(1L, SELECTION, String.class));
            assertRejected(invalid, () -> dao.get(1L, SELECTION, classes));
            assertRejected(invalid, () -> dao.get(1L, SELECTION, true));
            assertRejected(invalid, () -> dao.getOrNull(1L, SELECTION, String.class));
            assertRejected(invalid, () -> dao.getOrNull(1L, SELECTION, classes));
            assertRejected(invalid, () -> dao.getOrNull(1L, SELECTION, true));
        }

        final CrudReadOps<MetaEntity, Long, ?> reads = DaoUtil.getCrudReadOps(dao);
        verify(reads, never()).findFirst(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        verify(reads, never()).findOnlyOne(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        verify(reads, never()).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        verify(reads, never()).getOrNull(ArgumentMatchers.any(), ArgumentMatchers.<Collection<String>> any());
    }

    @ParameterizedTest(name = "unchecked={0}")
    @ValueSource(booleans = { false, true })
    void noExplicitSelectionOrNoJoinsSkipsJoinMetadataBeforeQuery(final boolean unchecked) throws SQLException {
        final CrudJoinEntityReadOps<MetaEntity, Long, ?> dao = unchecked ? mock(UncheckedMetaDao.class, CALLS_REAL_METHODS)
                : mock(CheckedMetaDao.class, CALLS_REAL_METHODS);
        final CrudReadOps<MetaEntity, Long, ?> reads = DaoUtil.getCrudReadOps(dao);
        final Condition cond = mock(Condition.class);
        final IllegalArgumentException invalid = new IllegalArgumentException("invalid join metadata");

        doReturn(Optional.empty()).when(reads).findFirst(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        doReturn(Optional.empty()).when(reads).findOnlyOne(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        doReturn(List.of()).when(reads).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        doReturn(null).when(reads).getOrNull(ArgumentMatchers.any(), ArgumentMatchers.<Collection<String>> any());

        try (MockedStatic<JoinInfo> joinInfo = invalidJoinMetadata(invalid)) {
            for (final List<String> selection : Arrays.<List<String>> asList(null, List.of())) {
                assertFalse(dao.findFirst(selection, String.class, cond).isPresent());
                assertFalse(dao.findOnlyOne(selection, List.of(String.class), cond).isPresent());
                assertEquals(List.of(), dao.list(selection, true, cond));
                assertNull(dao.getOrNull(1L, selection, String.class));
                assertFalse(dao.get(1L, selection, true).isPresent());
            }

            // An explicit selection needs no join metadata when no join entities are loaded.
            assertFalse(dao.findFirst(SELECTION, false, cond).isPresent());
            assertFalse(dao.findOnlyOne(SELECTION, List.<Class<?>> of(), cond).isPresent());
            assertEquals(List.of(), dao.list(SELECTION, false, cond));
            assertNull(dao.getOrNull(1L, SELECTION, List.<Class<?>> of()));
            assertFalse(dao.get(1L, SELECTION, false).isPresent());
        }

        verify(reads, times(3)).findFirst(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        verify(reads, times(3)).findOnlyOne(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        verify(reads, times(3)).list(ArgumentMatchers.<Collection<String>> any(), ArgumentMatchers.any(Condition.class));
        verify(reads, times(6)).getOrNull(ArgumentMatchers.any(), ArgumentMatchers.<Collection<String>> any());
    }

    private static CrudJoinEntityReadOps<ValAddrUser, Long, ?> valAddrDao(final boolean unchecked) {
        final CrudJoinEntityReadOps<ValAddrUser, Long, ?> dao = unchecked ? mock(UncheckedValAddrUserDao.class, CALLS_REAL_METHODS)
                : mock(CheckedValAddrUserDao.class, CALLS_REAL_METHODS);
        doReturn(unchecked ? UncheckedValAddrUserDao.class : CheckedValAddrUserDao.class).when(dao).targetDaoInterface();
        doReturn(ValAddrUser.class).when(dao).targetEntityClass();
        doReturn("val_addr_user").when(dao).targetTableName();
        return dao;
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void validateEveryClassBeforePopulatingOneParent(final boolean unchecked) throws SQLException {
        final var dao = valAddrDao(unchecked);
        final ValAddrUser parent = new ValAddrUser(1L, null);
        final var reads = DaoUtil.getCrudReadOps(dao);
        doReturn(parent).when(reads).getOrNull(1L, (Collection<String>) null);
        doReturn(Optional.of(parent)).when(reads).findFirst(null, ID_COND);
        doReturn(Optional.of(parent)).when(reads).findOnlyOne(null, ID_COND);

        assertTrue(assertThrows(IllegalArgumentException.class, () -> dao.get(1L, null, BOTH_VAL_CLASSES)).getMessage().contains("addressId"));
        assertThrows(IllegalArgumentException.class, () -> dao.findFirst(null, BOTH_VAL_CLASSES, ID_COND));
        assertThrows(IllegalArgumentException.class, () -> dao.findOnlyOne(null, BOTH_VAL_CLASSES, ID_COND));
        assertThrows(IllegalArgumentException.class, () -> dao.getOrNull(1L, null, List.of(ValOrder.class, String.class)));
        verify(dao, never()).loadJoinEntities(parent, ValOrder.class);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void validateMaterializedRowsBeforeLoadingTheFirstBatch(final boolean unchecked) throws SQLException {
        final var dao = valAddrDao(unchecked);
        final var reads = DaoUtil.getCrudReadOps(dao);
        final List<Long> ids = List.of(1L, 2L);
        final List<ValAddrUser> parents = List.of(new ValAddrUser(1L, 5L), new ValAddrUser(2L, null));
        doReturn(parents).when(reads).batchGet(ids, null, 1);
        doReturn(parents).when(reads).list((Collection<String>) null, ID_COND);

        assertThrows(IllegalArgumentException.class, () -> dao.batchGet(ids, null, BOTH_VAL_CLASSES, 1));
        assertThrows(IllegalArgumentException.class, () -> dao.batchGet(ids, null, ValAddress.class, 1));
        assertThrows(IllegalArgumentException.class, () -> dao.batchGet(ids, null, true, 1));
        assertThrows(IllegalArgumentException.class, () -> dao.list(null, BOTH_VAL_CLASSES, ID_COND));
        verify(dao, never()).loadJoinEntities(ArgumentMatchers.<Collection<ValAddrUser>> any(), ArgumentMatchers.<Class<?>> any());
        verify(dao, never()).loadAllJoinEntities(ArgumentMatchers.<Collection<ValAddrUser>> any());
    }

    private static boolean isSingleStringClassSet(final Collection<Class<?>> classes) {
        return classes instanceof Set && classes.size() == 1 && classes.contains(String.class);
    }

    @ParameterizedTest(name = "unchecked={0}")
    @ValueSource(booleans = { false, true })
    void findAndListWithDuplicateJoinEntityClassesAugmentSelectionWithDeduplicatedClasses(final boolean unchecked) throws SQLException {
        final JoinEntityHelper<BaseUser, ?> dao = baseUserDao(unchecked);
        final ReadOps<BaseUser, ?> reads = DaoUtil.getReadOps(dao);
        final Condition cond = mock(Condition.class);
        final BaseUser user = new BaseUser();
        final List<Class<?>> duplicates = List.of(String.class, String.class);

        doReturn(Optional.of(user)).when(reads).findFirst((Collection<String>) null, cond);
        doReturn(Optional.of(user)).when(reads).findOnlyOne((Collection<String>) null, cond);
        doReturn(List.of(user)).when(reads).list((Collection<String>) null, cond);
        doNothing().when(dao).loadJoinEntities(user, String.class);
        doNothing().when(dao).loadJoinEntities(List.of(user), String.class);

        try (MockedStatic<DaoUtil> daoUtil = Mockito.mockStatic(DaoUtil.class, CALLS_REAL_METHODS)) {
            assertSame(user, dao.findFirst(null, duplicates, cond).get());
            assertSame(user, dao.findOnlyOne(null, duplicates, cond).get());
            assertEquals(List.of(user), dao.list(null, duplicates, cond));

            daoUtil.verify(() -> DaoUtil.includeSourceJoinPropNames(eq(dao), isNull(),
                    ArgumentMatchers.<Collection<Class<?>>> argThat(JoinEntityReadOpsTest::isSingleStringClassSet)), times(3));
        }

        verify(dao, times(2)).loadJoinEntities(user, String.class);
        verify(dao, times(1)).loadJoinEntities(List.of(user), String.class);
    }

    // ---- stream: batch validation, snapshots, pinning, and mandatory-transaction routing ----

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void validateTheCurrentStreamBatchBeforeTheFirstClass(final boolean unchecked) throws SQLException {
        final var dao = valAddrDao(unchecked);
        final ValAddrUser parent = new ValAddrUser(1L, null);
        doReturn(Stream.of(parent)).when(DaoUtil.getReadOps(dao)).stream((Collection<String>) null, ID_COND);

        try (Stream<ValAddrUser> stream = dao.stream(null, BOTH_VAL_CLASSES, ID_COND)) {
            assertThrows(IllegalArgumentException.class, stream::toList);
        }
        verify(dao, never()).loadJoinEntities(List.of(parent), ValOrder.class);
    }

    private static CheckedStreamUserDao checkedStreamDao(final StreamUser user) throws SQLException {
        final CheckedStreamUserDao dao = mock(CheckedStreamUserDao.class, CALLS_REAL_METHODS);
        doReturn(StreamUser.class).when(dao).targetEntityClass();
        doReturn(Stream.of(user)).when(dao).stream((Collection<String>) null, COND);
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.<Collection<StreamUser>> any(), ArgumentMatchers.<Class<?>> any());
        return dao;
    }

    private static UncheckedStreamUserDao uncheckedStreamDao(final StreamUser user) {
        final UncheckedStreamUserDao dao = mock(UncheckedStreamUserDao.class, CALLS_REAL_METHODS);
        doReturn(StreamUser.class).when(dao).targetEntityClass();
        doReturn(Stream.of(user)).when(dao).stream((Collection<String>) null, COND);
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.<Collection<StreamUser>> any(), ArgumentMatchers.<Class<?>> any());
        return dao;
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void creationPinOverridesConsumerPinOnlyDuringJoinedReads(final boolean fail) throws SQLException {
        final StreamUser user = new StreamUser();
        final CheckedStreamUserDao dao = checkedStreamDao(user);
        final DataSource selected = mock(DataSource.class);
        final DataSource consumer = mock(DataSource.class);
        final SQLException failure = new SQLException("load failed");
        doAnswer(call -> {
            assertSame(selected, DaoUtil.pinnedDataSource(dao));
            return Stream.of(user).onEach(row -> assertSame(selected, DaoUtil.pinnedDataSource(dao)));
        }).when(dao).stream((Collection<String>) null, COND);
        doAnswer(call -> {
            assertSame(selected, DaoUtil.pinnedDataSource(dao));
            if (fail) {
                throw failure;
            }
            return null;
        }).when(dao).loadJoinEntities(ArgumentMatchers.<Collection<StreamUser>> any(), eq(String.class));

        try (Stream<StreamUser> stream = DaoUtil.withPinnedDataSource(dao, selected, () -> dao.stream(null, String.class, COND))) {
            assertNull(DaoUtil.pinnedDataSource(dao));
            DaoUtil.withPinnedDataSource(dao, consumer, () -> {
                if (fail) {
                    assertSame(failure, assertThrows(UncheckedSQLException.class, stream::toList).getCause());
                } else {
                    assertEquals(List.of(user), stream.onEach(row -> assertSame(consumer, DaoUtil.pinnedDataSource(dao))).toList());
                }
                assertSame(consumer, DaoUtil.pinnedDataSource(dao));
                return null;
            });
        }
        verify(dao, never()).dataSource();
        assertNull(DaoUtil.pinnedDataSource(dao));
    }

    @Test
    void unpinnedStreamPicksUpTheRouteAtTraversal() throws SQLException {
        final StreamUser user = new StreamUser();
        final CheckedStreamUserDao dao = checkedStreamDao(user);
        final DataSource source = mock(DataSource.class);
        doAnswer(call -> {
            assertSame(source, DaoUtil.pinnedDataSource(dao));
            return Stream.of(user);
        }).when(dao).stream((Collection<String>) null, COND);
        try (Stream<StreamUser> stream = dao.stream(null, List.of(String.class), COND)) {
            verify(dao, never()).stream((Collection<String>) null, COND);
            assertEquals(List.of(user), DaoUtil.withPinnedDataSource(dao, source, stream::toList));
        }
        verify(dao, never()).dataSource();
        assertNull(DaoUtil.pinnedDataSource(dao));
    }

    @Test
    void checkedStream_clearingSingleElementListAfterStreamReturnedStillLoadsRequestedClass() throws SQLException {
        final StreamUser user = new StreamUser();
        final CheckedStreamUserDao dao = checkedStreamDao(user);
        final List<Class<?>> classes = new ArrayList<>(List.of(String.class));

        try (Stream<StreamUser> stream = dao.stream(null, classes, COND)) {
            classes.clear();
            assertEquals(List.of(user), stream.toList());
        }

        verify(dao, times(1)).loadJoinEntities(List.of(user), String.class);
    }

    @Test
    void checkedStream_changingSetAfterStreamReturnedDoesNotChangeLoadedClasses() throws SQLException {
        final StreamUser user = new StreamUser();
        final CheckedStreamUserDao dao = checkedStreamDao(user);
        final Set<Class<?>> classes = new LinkedHashSet<>(List.of(String.class, Long.class));

        try (Stream<StreamUser> stream = dao.stream(null, classes, COND)) {
            classes.remove(Long.class);
            classes.add(Integer.class);
            assertEquals(List.of(user), stream.toList());
        }

        verify(dao, times(1)).loadJoinEntities(List.of(user), String.class);
        verify(dao, times(1)).loadJoinEntities(List.of(user), Long.class);
        verify(dao, never()).loadJoinEntities(ArgumentMatchers.<Collection<StreamUser>> any(), eq(Integer.class));
    }

    @Test
    void checkedStream_duplicateClassesAreLoadedOnce() throws SQLException {
        final StreamUser user = new StreamUser();
        final CheckedStreamUserDao dao = checkedStreamDao(user);
        final List<Class<?>> classes = new ArrayList<>(List.of(String.class, Long.class, String.class));

        try (Stream<StreamUser> stream = dao.stream(null, classes, COND)) {
            classes.clear();
            assertEquals(List.of(user), stream.toList());
        }

        verify(dao, times(1)).loadJoinEntities(List.of(user), String.class);
        verify(dao, times(1)).loadJoinEntities(List.of(user), Long.class);
        verify(dao, times(2)).loadJoinEntities(ArgumentMatchers.<Collection<StreamUser>> any(), ArgumentMatchers.<Class<?>> any());
    }

    @Test
    void uncheckedStream_changingCollectionAfterStreamReturnedDoesNotChangeLoadedClasses() {
        final StreamUser user = new StreamUser();
        final UncheckedStreamUserDao dao = uncheckedStreamDao(user);
        final List<Class<?>> single = new ArrayList<>(List.of(String.class));

        try (Stream<StreamUser> stream = dao.stream(null, single, COND)) {
            single.clear();
            assertEquals(List.of(user), stream.toList());
        }

        verify(dao, times(1)).loadJoinEntities(List.of(user), String.class);

        final StreamUser other = new StreamUser();
        final UncheckedStreamUserDao setDao = uncheckedStreamDao(other);
        final Set<Class<?>> set = new LinkedHashSet<>(List.of(String.class));

        try (Stream<StreamUser> stream = setDao.stream(null, set, COND)) {
            set.add(Integer.class);
            assertEquals(List.of(other), stream.toList());
        }

        verify(setDao, times(1)).loadJoinEntities(List.of(other), String.class);
        verify(setDao, never()).loadJoinEntities(ArgumentMatchers.<Collection<StreamUser>> any(), eq(Integer.class));
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(strings = { "id > 0", "id > 0 // note\n AND id < 3" })
    void mandatoryStreamUsesTheTransactionRouteForParentAndChildren(final String sql) throws SQLException {
        final JdbcDataSource first = new JdbcDataSource();
        final JdbcDataSource second = new JdbcDataSource();
        first.setURL("jdbc:h2:mem:join_stream_a_" + System.nanoTime());
        second.setURL("jdbc:h2:mem:join_stream_b_" + System.nanoTime());
        final AtomicInteger calls = new AtomicInteger();
        try (var a = first.getConnection();
             var b = second.getConnection()) {
            for (final var connection : List.of(a, b)) {
                JdbcUtil.executeUpdate(connection, "CREATE TABLE stream_parent (id BIGINT PRIMARY KEY)");
                JdbcUtil.executeUpdate(connection, "CREATE TABLE stream_child (id BIGINT PRIMARY KEY, parent_id BIGINT)");
            }
            JdbcUtil.executeUpdate(b, "INSERT INTO stream_parent VALUES (2)");
            JdbcUtil.executeUpdate(b, "INSERT INTO stream_child VALUES (20, 2)");
            final RoutedStreamDao dao = JdbcUtil.createDao(RoutedStreamDao.class, first);
            ROUTE.set(() -> calls.getAndIncrement() == 0 ? first : second);
            try (var transaction = JdbcUtil.beginTransaction(first)) {
                // These rows are visible only through the connection verified by MANDATORY.
                JdbcUtil.executeUpdate(first, "INSERT INTO stream_parent VALUES (1)");
                JdbcUtil.executeUpdate(first, "INSERT INTO stream_child VALUES (10, 1)");
                try (var stream = dao.stream(null, true, Filters.expr(sql))) {
                    assertEquals(1, calls.get());
                    assertNull(DaoUtil.pinnedDataSource(dao));
                    final StreamParent row = stream.onEach(parent -> assertNull(DaoUtil.pinnedDataSource(dao))).first().get();
                    assertEquals(1L, row.id);
                    assertEquals(10L, row.children.getFirst().id);
                    assertEquals(1, calls.get());
                }
            }
            assertNull(DaoUtil.pinnedDataSource(dao));
        } finally {
            ROUTE.remove();
        }
    }

    @Test
    void streamHasLazyEvaluationAnnotationAndUncheckedDeleteOpsHierarchyIsDecoupled() throws IOException {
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

    // ---- loadJoinEntities: identity-set deduplication ----

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    @SuppressWarnings("unchecked")
    void duplicateNamesFromAnIdentitySetAreLoadedAndDeletedOnce(final boolean unchecked) throws SQLException {
        final var dao = valAddrDao(unchecked);
        final ValAddrUser parent = new ValAddrUser(1L, 5L);
        final Set<String> names = Collections.newSetFromMap(new IdentityHashMap<>());
        names.add("orders");
        names.add(new String("orders"));
        assertEquals(2, names.size());

        dao.loadJoinEntities(parent, names);
        verify(dao, times(1)).loadJoinEntities(parent, "orders");

        final JoinEntityDeleteOps<ValAddrUser, ?> deletes = (JoinEntityDeleteOps<ValAddrUser, ?>) dao;
        doReturn(2).when(deletes).deleteJoinEntities(parent, "orders");
        assertEquals(2, deletes.deleteJoinEntities(parent, names));
        verify(deletes, times(1)).deleteJoinEntities(parent, "orders");
    }

    @Test
    void snapshotJoinEntityPropNamesReusesDistinctSet() {
        final Collection<String> first = JoinEntityReadOps.snapshotJoinEntityPropNames(List.of("a", "b", "a"));
        assertTrue(first instanceof Set<?>);
        assertEquals(List.of("a", "b"), new ArrayList<>(first));
        assertSame(first, JoinEntityReadOps.snapshotJoinEntityPropNames(first));

        final Collection<Class<?>> classes = JoinEntityReadOps.distinctJoinEntityClasses(List.of(ValOrder.class, ValAddress.class, ValOrder.class));
        assertTrue(classes instanceof Set<?>);
        assertEquals(2, classes.size());
    }

    @Test
    void snapshotJoinEntityPropNamesExactClassFastPathVsCustomSubclass() {
        final HashSet<String> exactHashSet = new HashSet<>(List.of("orders", "address"));
        final List<String> hashSetOrder = List.copyOf(exactHashSet);
        final Collection<String> hashSetSnapshot = JoinEntityReadOps.snapshotJoinEntityPropNames(exactHashSet);
        assertNotSame(exactHashSet, hashSetSnapshot);
        assertEquals(hashSetOrder, List.copyOf(hashSetSnapshot));
        exactHashSet.add("extra");
        exactHashSet.remove("orders");
        assertEquals(hashSetOrder, List.copyOf(hashSetSnapshot));

        final LinkedHashSet<String> exactLinkedHashSet = new LinkedHashSet<>(List.of("address", "orders"));
        final Collection<String> linkedSnapshot = JoinEntityReadOps.snapshotJoinEntityPropNames(exactLinkedHashSet);
        assertNotSame(exactLinkedHashSet, linkedSnapshot);
        exactLinkedHashSet.clear();
        assertEquals(List.of("address", "orders"), List.copyOf(linkedSnapshot));

        // Anonymous subclass of HashSet is NOT exact HashSet.class and must be copied into a fresh LinkedHashSet.
        final HashSet<String> customHashSetSubclass = new HashSet<>(List.of("orders", "address")) {
            private static final long serialVersionUID = 1L;
        };
        final Collection<String> copiedSubclass = JoinEntityReadOps.snapshotJoinEntityPropNames(customHashSetSubclass);
        assertNotSame(customHashSetSubclass, copiedSubclass);
        assertEquals(Set.of("orders", "address"), new HashSet<>(copiedSubclass));

        // Identity-based Set holding two equal String instances must deduplicate to one element.
        final Set<String> identitySet = Collections.newSetFromMap(new IdentityHashMap<>());
        identitySet.add(new String("orders"));
        identitySet.add(new String("orders"));
        assertEquals(2, identitySet.size());
        final Collection<String> deduped = JoinEntityReadOps.snapshotJoinEntityPropNames(identitySet);
        assertEquals(List.of("orders"), new ArrayList<>(deduped));
    }

    @Test
    void loadJoinEntitiesRejectsNullElementEvenWhenJoinPropNamesEmpty() {
        final CheckedValAddrUserDao checked = mock(CheckedValAddrUserDao.class, CALLS_REAL_METHODS);
        doReturn(CheckedValAddrUserDao.class).when(checked).targetDaoInterface();
        doReturn(ValAddrUser.class).when(checked).targetEntityClass();
        doReturn("val_addr_user").when(checked).targetTableName();

        final UncheckedValAddrUserDao unchecked = mock(UncheckedValAddrUserDao.class, CALLS_REAL_METHODS);
        doReturn(UncheckedValAddrUserDao.class).when(unchecked).targetDaoInterface();
        doReturn(ValAddrUser.class).when(unchecked).targetEntityClass();
        doReturn("val_addr_user").when(unchecked).targetTableName();

        final List<ValAddrUser> withNull = Arrays.asList(new ValAddrUser(1L, 5L), null);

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
    void loadInParallelNullEntityAndEmptyPropNamesDoNotInvokeExecutor() {
        final CheckedValAddrUserDao dao = mock(CheckedValAddrUserDao.class, CALLS_REAL_METHODS);
        doAnswer(inv -> {
            throw new AssertionError("executor() must not be called");
        }).when(dao).executor();

        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities((ValAddrUser) null, List.of("orders"), true));
        assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntities((ValAddrUser) null, true));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent((ValAddrUser) null, List.of("orders"), true));
        assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntitiesIfAbsent((ValAddrUser) null, true));

        final UncheckedValAddrUserDao uDao = mock(UncheckedValAddrUserDao.class, CALLS_REAL_METHODS);
        doAnswer(inv -> {
            throw new AssertionError("executor() must not be called");
        }).when(uDao).executor();

        assertThrows(IllegalArgumentException.class, () -> uDao.loadJoinEntities((ValAddrUser) null, List.of("orders"), true));
        assertThrows(IllegalArgumentException.class, () -> uDao.loadAllJoinEntities((ValAddrUser) null, true));
        assertThrows(IllegalArgumentException.class, () -> uDao.loadJoinEntitiesIfAbsent((ValAddrUser) null, List.of("orders"), true));
        assertThrows(IllegalArgumentException.class, () -> uDao.loadAllJoinEntitiesIfAbsent((ValAddrUser) null, true));

        // Collection inParallel=true with empty propNames must not copy entities via toArray() or invoke executor().
        final Collection<ValAddrUser> noToArray = new ArrayList<>(List.of(new ValAddrUser(1L, 5L))) {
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

    @ParameterizedTest(name = "unchecked={0}")
    @ValueSource(booleans = { false, true })
    void loadAllInParallel_noEntities_returnsWithoutInvokingExecutor(final boolean unchecked) {
        final JoinEntityHelper<ValAddrUser, ?> dao = unchecked ? mock(UncheckedValAddrUserDao.class, CALLS_REAL_METHODS)
                : mock(CheckedValAddrUserDao.class, CALLS_REAL_METHODS);
        doAnswer(inv -> {
            throw new AssertionError("executor() must not be called");
        }).when(dao).executor();

        for (final Collection<ValAddrUser> none : Arrays.<Collection<ValAddrUser>> asList(null, List.of(), new ArrayList<>())) {
            assertDoesNotThrow(() -> dao.loadAllJoinEntities(none, true));
            assertDoesNotThrow(() -> dao.loadAllJoinEntitiesIfAbsent(none, true));
        }

        // With an owner to load, the executor is requested as before.
        final List<ValAddrUser> owners = List.of(new ValAddrUser(1L, 5L));
        assertThrows(AssertionError.class, () -> dao.loadAllJoinEntities(owners, true));
        assertThrows(AssertionError.class, () -> dao.loadAllJoinEntitiesIfAbsent(owners, true));
    }

    interface StandaloneUncheckedJoinOnly extends UncheckedJoinEntityHelper<ValAddrUser, UncheckedValAddrUserDao> {
    }

    @Test
    void standaloneJoinHelperCanDelegateEachDistinctPropertyWithoutADataSource() {
        final StandaloneUncheckedJoinOnly helper = mock(StandaloneUncheckedJoinOnly.class, CALLS_REAL_METHODS);
        doReturn(UncheckedValAddrUserDao.class).when(helper).targetDaoInterface();
        doReturn(ValAddrUser.class).when(helper).targetEntityClass();
        doReturn("val_addr_user").when(helper).targetTableName();
        final ValAddrUser parent = new ValAddrUser(1L, 5L);

        helper.loadJoinEntities(parent, List.of("orders", "address", "orders"));

        verify(helper).loadJoinEntities(parent, "orders", null);
        verify(helper).loadJoinEntities(parent, "address", null);
    }

    @Test
    void joinLoaderChecksAllClassesMappedBeforeCheckingEntityKeys() {
        final CheckedValAddrUserDao dao = mock(CheckedValAddrUserDao.class, CALLS_REAL_METHODS);
        doReturn(CheckedValAddrUserDao.class).when(dao).targetDaoInterface();
        doReturn(ValAddrUser.class).when(dao).targetEntityClass();
        doReturn("val_addr_user").when(dao).targetTableName();

        // Single entity: null key would fail key check for ValOrder, while 2nd class (String.class) is unmapped.
        final ValAddrUser nullKeyParent = new ValAddrUser(null, null);
        final IllegalArgumentException ex = assertThrows(IllegalArgumentException.class,
                () -> JoinLoader.load(dao, nullKeyParent, List.of(ValOrder.class, String.class)));
        assertTrue(ex.getMessage().contains("No joined property of type"), ex.getMessage());

        // Batch overload: also validates all requested classes are mapped before validating entity keys.
        final List<ValAddrUser> nullKeyParents = List.of(nullKeyParent, new ValAddrUser(1L, 5L));
        final IllegalArgumentException batchEx = assertThrows(IllegalArgumentException.class,
                () -> JoinLoader.loadBatches(dao, nullKeyParents, List.of(ValOrder.class, String.class), 1));
        assertTrue(batchEx.getMessage().contains("No joined property of type"), batchEx.getMessage());
    }

    // ---- loadAllJoinEntities / loadAllJoinEntitiesIfAbsent / deleteAllJoinEntities (entity without @JoinedBy) ----

    private static JoinEntityHelper<PlainEntity, ?> plainDao(final boolean unchecked) {
        final JoinEntityHelper<PlainEntity, ?> dao = unchecked ? mock(PlainUncheckedJoinDao.class, CALLS_REAL_METHODS)
                : mock(PlainJoinDao.class, CALLS_REAL_METHODS);
        doReturn(unchecked ? PlainUncheckedJoinDao.class : PlainJoinDao.class).when(dao).targetDaoInterface();
        doReturn(PlainEntity.class).when(dao).targetEntityClass();
        doReturn("plain_entity").when(dao).targetTableName();
        doReturn(DIRECT).when(dao).executor();
        return dao;
    }

    private static List<List<PlainEntity>> plainListsWithNull() {
        return List.of(Arrays.asList(new PlainEntity(), null), Arrays.asList(null, new PlainEntity()));
    }

    @ParameterizedTest(name = "unchecked={0}")
    @ValueSource(booleans = { false, true })
    void loadAllJoinEntitiesRejectsNullElementEvenWithoutJoinedByProperties(final boolean unchecked) {
        final JoinEntityHelper<PlainEntity, ?> dao = plainDao(unchecked);

        for (final Collection<PlainEntity> entities : plainListsWithNull()) {
            assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntities(entities));
            assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntities(entities, false));
            assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntities(entities, true));
            assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntities(entities, DIRECT));
        }
    }

    @ParameterizedTest(name = "unchecked={0}")
    @ValueSource(booleans = { false, true })
    void loadAllJoinEntitiesIfAbsentRejectsNullElementEvenWithoutJoinedByProperties(final boolean unchecked) {
        final JoinEntityHelper<PlainEntity, ?> dao = plainDao(unchecked);

        for (final Collection<PlainEntity> entities : plainListsWithNull()) {
            assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntitiesIfAbsent(entities));
            assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntitiesIfAbsent(entities, false));
            assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntitiesIfAbsent(entities, true));
            assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntitiesIfAbsent(entities, DIRECT));
        }
    }

    @ParameterizedTest(name = "unchecked={0}")
    @ValueSource(booleans = { false, true })
    void deleteAllJoinEntitiesRejectsNullElementEvenWithoutJoinedByProperties(final boolean unchecked) {
        final JoinEntityHelper<PlainEntity, ?> dao = plainDao(unchecked);

        for (final Collection<PlainEntity> entities : plainListsWithNull()) {
            assertThrows(IllegalArgumentException.class, () -> dao.deleteAllJoinEntities(entities));
            assertThrows(IllegalArgumentException.class, () -> dao.deleteAllJoinEntities(entities, false));
            assertThrows(IllegalArgumentException.class, () -> dao.deleteAllJoinEntities(entities, true));
            assertThrows(IllegalArgumentException.class, () -> dao.deleteAllJoinEntities(entities, DIRECT));
        }
    }

    @ParameterizedTest(name = "unchecked={0}")
    @ValueSource(booleans = { false, true })
    void allJoinOverloadsWithValidOrNoEntitiesAndNoJoinPropertyAreNoOps(final boolean unchecked) throws Exception {
        final JoinEntityHelper<PlainEntity, ?> dao = plainDao(unchecked);
        final List<PlainEntity> entities = List.of(new PlainEntity(), new PlainEntity());

        // Nothing to load or delete: no statement runs (the mock has no data source).
        assertDoesNotThrow(() -> dao.loadAllJoinEntities(entities));
        assertDoesNotThrow(() -> dao.loadAllJoinEntities(entities, true));
        assertDoesNotThrow(() -> dao.loadAllJoinEntities(entities, DIRECT));
        assertDoesNotThrow(() -> dao.loadAllJoinEntitiesIfAbsent(entities));
        assertDoesNotThrow(() -> dao.loadAllJoinEntitiesIfAbsent(entities, true));
        assertDoesNotThrow(() -> dao.loadAllJoinEntitiesIfAbsent(entities, DIRECT));
        assertEquals(0, dao.deleteAllJoinEntities(entities));
        assertEquals(0, dao.deleteAllJoinEntities(entities, true));
        assertEquals(0, dao.deleteAllJoinEntities(entities, DIRECT));

        for (final Collection<PlainEntity> none : Arrays.<Collection<PlainEntity>> asList(null, new ArrayList<>())) {
            assertDoesNotThrow(() -> dao.loadAllJoinEntities(none));
            assertDoesNotThrow(() -> dao.loadAllJoinEntities(none, DIRECT));
            assertDoesNotThrow(() -> dao.loadAllJoinEntitiesIfAbsent(none));
            assertDoesNotThrow(() -> dao.loadAllJoinEntitiesIfAbsent(none, DIRECT));
            assertEquals(0, dao.deleteAllJoinEntities(none));
            assertEquals(0, dao.deleteAllJoinEntities(none, DIRECT));
        }
    }

    @ParameterizedTest(name = "unchecked={0}")
    @ValueSource(booleans = { false, true })
    void allJoinOverloadsRejectNullExecutorFirst(final boolean unchecked) {
        final JoinEntityHelper<PlainEntity, ?> dao = plainDao(unchecked);
        final List<PlainEntity> entities = List.of(new PlainEntity());

        assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntities(entities, (Executor) null));
        assertThrows(IllegalArgumentException.class, () -> dao.loadAllJoinEntitiesIfAbsent(entities, (Executor) null));
        assertThrows(IllegalArgumentException.class, () -> dao.deleteAllJoinEntities(entities, (Executor) null));
    }

    // ---- loadJoinEntitiesIfAbsent: absent owners & targetEntityClass fallback ----

    private final List<Load> loads = new ArrayList<>();

    private JoinEntityHelper<Owner, ?> ownerDao(final boolean unchecked) throws Exception {
        final JoinEntityHelper<Owner, ?> dao = unchecked ? mock(UncheckedOwnerDao.class, CALLS_REAL_METHODS) : mock(CheckedOwnerDao.class, CALLS_REAL_METHODS);
        doReturn(Owner.class).when(dao).targetEntityClass();
        doReturn(unchecked ? UncheckedOwnerDao.class : CheckedOwnerDao.class).when(dao).targetDaoInterface();
        doReturn("owner").when(dao).targetTableName();
        doAnswer(invocation -> {
            loads.add(new Load(List.copyOf(invocation.<Collection<Owner>> getArgument(0)), invocation.getArgument(1)));
            return null;
        }).when(dao).loadJoinEntities(any(Collection.class), any(String.class), eq(null));
        return dao;
    }

    /** One owner per character: 'L' has its items loaded, '-' has not. */
    private static List<Owner> owners(final String pattern) {
        final List<Owner> owners = new ArrayList<>();
        for (int i = 0; i < pattern.length(); i++) {
            final Owner owner = new Owner();
            owner.setId(i + 1L);
            owner.setItems(pattern.charAt(i) == 'L' ? List.of() : null);
            owner.setNotes(List.of());
            owners.add(owner);
        }
        return owners;
    }

    @ParameterizedTest
    @CsvSource({ "-, 1", "---, 1 2 3", "--L, 1 2", "L--, 2 3", "-L-L-, 1 3 5", "LL-, 3", "-LL, 1", "L, ''", "LLL, ''" })
    void loadIfAbsentLoadsOnlyOwnersWithoutAssociationInEncounterOrder(final String pattern, final String expectedIds) throws Exception {
        for (final boolean unchecked : new boolean[] { false, true }) {
            loads.clear();
            final List<Owner> owners = owners(pattern);

            ownerDao(unchecked).loadJoinEntitiesIfAbsent(unchecked ? new LinkedHashSet<>(owners) : owners, "items");

            final String loaded = loads.isEmpty() ? "" : String.join(" ", N.map(loads.getFirst().owners(), it -> String.valueOf(it.getId())));
            assertEquals(expectedIds, loaded);
            assertEquals(expectedIds.isEmpty() ? 0 : 1, loads.size());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void loadIfAbsentOnNonListCollectionLoadsOnlyMissingPropertiesOfEachOwner(final boolean unchecked) throws Exception {
        final JoinEntityHelper<Owner, ?> dao = ownerDao(unchecked);
        final List<Owner> owners = owners("L-L-");
        owners.get(0).setNotes(null);

        for (final Executor executor : new Executor[] { null, DIRECT }) {
            loads.clear();
            if (executor == null) {
                dao.loadJoinEntitiesIfAbsent(new LinkedHashSet<>(owners), List.of("items", "notes", "items"));
            } else {
                dao.loadJoinEntitiesIfAbsent(new LinkedHashSet<>(owners), List.of("items", "notes", "items"), executor);
            }

            assertEquals(List.of("items", "notes"), N.map(loads, Load::name));
            assertEquals(List.of(owners.get(1), owners.get(3)), loads.get(0).owners());
            assertSame(owners.get(0), loads.get(1).owners().getFirst());
        }

        // A loaded property needs no valid key; a missing one does, on any owner, before anything is loaded.
        loads.clear();
        owners.get(2).setId(null);
        dao.loadJoinEntitiesIfAbsent(new LinkedHashSet<>(owners), List.of("items", "notes"));
        assertEquals(2, loads.size());

        loads.clear();
        owners.get(3).setId(null);
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(new LinkedHashSet<>(owners), List.of("notes", "items")));
        assertEquals(List.of(), loads);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void missingPropertiesUseOwnerClassWhenDaoOmitsEntityType(final boolean unchecked) throws Exception {
        final JoinEntityHelper<Owner, ?> dao = ownerDao(unchecked);
        doReturn(null).when(dao).targetEntityClass();
        final Owner owner = owners("-").getFirst();

        dao.loadJoinEntitiesIfAbsent(owner, List.of("items", "notes"));
        verify(dao).loadJoinEntities(owner, "items", null);

        dao.loadJoinEntitiesIfAbsent(List.of(owner), List.of("items", "notes"), DIRECT);
        assertEquals(List.of(new Load(List.of(owner), "items")), loads);

        owner.setId(null);
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(owner, List.of("items")));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.of(owner), List.of("items")));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void joinDiscoveryUsesOwnerClassWhenDaoOmitsEntityType(final boolean unchecked) throws Exception {
        final JoinEntityHelper<Owner, ?> dao = ownerDao(unchecked);
        doReturn(null).when(dao).targetEntityClass();
        final List<Owner> owners = owners("-L");
        final Owner owner = owners.getFirst();

        dao.loadJoinEntitiesIfAbsent(owner, Item.class);
        dao.loadAllJoinEntitiesIfAbsent(owner);
        dao.loadAllJoinEntitiesIfAbsent(owner, DIRECT);
        verify(dao, times(3)).loadJoinEntities(owner, "items", null);

        dao.loadJoinEntitiesIfAbsent(owners, Item.class);
        dao.loadAllJoinEntitiesIfAbsent(owners);
        dao.loadAllJoinEntitiesIfAbsent(owners, DIRECT);
        final Load expected = new Load(List.of(owner), "items");
        assertEquals(List.of(expected, expected, expected), loads);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void loadIfAbsentWithNoPropertyNamesStillRejectsNullOwner(final boolean unchecked) throws Exception {
        final JoinEntityHelper<Owner, ?> dao = ownerDao(unchecked);
        final List<Owner> withNull = Arrays.asList(new Owner(), null);

        for (final Collection<String> none : Arrays.<Collection<String>> asList(null, List.of())) {
            assertThrows(IllegalArgumentException.class, () -> JoinEntityReadOps.checkJoinEntityPropNamesIfAbsent(dao, withNull, none));
            assertEquals(List.of(), JoinEntityReadOps.checkJoinEntityPropNamesIfAbsent(dao, List.of(new Owner()), none));
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(withNull, none));
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(withNull, none, DIRECT));
            dao.loadJoinEntitiesIfAbsent(List.of(new Owner()), none);
            dao.loadJoinEntitiesIfAbsent((Collection<Owner>) null, none, DIRECT);
        }

        assertEquals(List.of(), loads);
    }

    // ---- loadJoinEntitiesIfAbsent: property name resolution (DAO entity class, exact canonical names) ----

    private static JoinEntityHelper<BaseUser, ?> baseUserDao(final boolean unchecked) {
        final JoinEntityHelper<BaseUser, ?> dao = unchecked ? mock(UncheckedBaseUserDao.class, CALLS_REAL_METHODS)
                : mock(CheckedBaseUserDao.class, CALLS_REAL_METHODS);
        doReturn(BaseUser.class).when(dao).targetEntityClass();
        return dao;
    }

    private static void assertRejectedAsNotInDaoEntityClass(final Executable call) {
        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, call);
        assertTrue(e.getMessage().contains("subOnly") && e.getMessage().contains(BaseUser.class.getSimpleName()), e.getMessage());
    }

    @ParameterizedTest(name = "unchecked={0}")
    @ValueSource(booleans = { false, true })
    void loadJoinEntitiesIfAbsentRejectsSubclassOnlyProperty(final boolean unchecked) throws SQLException {
        final JoinEntityHelper<BaseUser, ?> dao = baseUserDao(unchecked);

        // Absent (null) and present values: the name is resolved against BaseUser, the DAO's entity class, not runtime SubUser.
        for (final Object subOnlyValue : new Object[] { null, "loaded" }) {
            final SubUser sub = new SubUser();
            sub.setSubOnly(subOnlyValue);

            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(sub, "subOnly"));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(sub, "subOnly", null));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(List.of(sub), "subOnly"));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(List.of(sub), "subOnly", null));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(sub, List.of("subOnly")));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(sub, List.of("subOnly"), false));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(sub, List.of("subOnly"), DIRECT));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(List.of(sub), List.of("subOnly")));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(List.of(sub), List.of("subOnly"), false));
            assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(List.of(sub), List.of("subOnly"), DIRECT));
        }

        assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(List.<BaseUser> of(), "subOnly"));
        assertRejectedAsNotInDaoEntityClass(() -> dao.loadJoinEntitiesIfAbsent(List.<BaseUser> of(), List.of("subOnly")));

        verify(dao, never()).loadJoinEntities(ArgumentMatchers.<BaseUser> any(), ArgumentMatchers.anyString(), ArgumentMatchers.any());
        verify(dao, never()).loadJoinEntities(ArgumentMatchers.<Collection<BaseUser>> any(), ArgumentMatchers.anyString(), ArgumentMatchers.any());
    }

    @ParameterizedTest(name = "unchecked={0}")
    @ValueSource(booleans = { false, true })
    void loadJoinEntitiesIfAbsentOnSubclassInstanceWithDaoPropertyLoadsOnlyWhenAbsent(final boolean unchecked) throws SQLException {
        final JoinEntityHelper<BaseUser, ?> dao = baseUserDao(unchecked);
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.<BaseUser> any(), eq("orders"), ArgumentMatchers.any());
        doNothing().when(dao).loadJoinEntities(ArgumentMatchers.<Collection<BaseUser>> any(), eq("orders"), ArgumentMatchers.any());

        final SubUser absent = new SubUser();
        final SubUser present = new SubUser();
        present.setOrders("loaded");

        dao.loadJoinEntitiesIfAbsent(absent, "orders");
        dao.loadJoinEntitiesIfAbsent(present, "orders");
        dao.loadJoinEntitiesIfAbsent(List.<BaseUser> of(absent, present), "orders");

        verify(dao, times(1)).loadJoinEntities(absent, "orders", null);
        verify(dao, never()).loadJoinEntities(present, "orders", null);
        verify(dao, times(1)).loadJoinEntities(List.of(absent), "orders", null);
    }

    @ParameterizedTest(name = "unchecked={0}")
    @ValueSource(booleans = { false, true })
    void loadJoinEntitiesIfAbsentRejectsNonCanonicalNameInEveryOverload(final boolean unchecked) {
        final JoinEntityHelper<BaseUser, ?> dao = baseUserDao(unchecked);
        final BaseUser user = new BaseUser();

        for (final String nonCanonical : List.of("ORDERS", "Orders", "_orders")) {
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(user, nonCanonical));
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.of(user), nonCanonical));
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(user, List.of(nonCanonical), false));
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.of(user), List.of(nonCanonical), false));
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.<BaseUser> of(), List.of(nonCanonical)));
            assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntitiesIfAbsent(List.<BaseUser> of(), List.of(nonCanonical), DIRECT));
        }
    }

    @Test
    void loadJoinEntitiesIfAbsentSnapshotsPropNamesBeforeOwners() throws SQLException {
        final CheckedValAddrUserDao dao = mock(CheckedValAddrUserDao.class, CALLS_REAL_METHODS);
        final Collection<String> shrinkingNames = new ArrayList<>(List.of("orders")) {
            @Override
            public Object[] toArray() {
                return new Object[0];
            }
        };
        final Collection<ValAddrUser> failToArrayOwners = new ArrayList<>(List.of(new ValAddrUser(1L, 5L))) {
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
        @JoinedBy("id=userId")
        private List<ValOrder> orders;
        int getCount;

        public CountingParent(final Long id, final List<ValOrder> orders) {
            this.id = id;
            this.orders = orders;
        }

        public List<ValOrder> getOrders() {
            getCount++;
            return orders;
        }

        public void setOrders(final List<ValOrder> orders) {
            this.orders = orders;
        }
    }

    interface CountingParentDao extends Dao<CountingParent, CountingParentDao>, JoinEntityHelper<CountingParent, CountingParentDao> {
    }

    @Test
    void checkJoinEntityPropNamesIfAbsentCallsTargetEntityClassOnceAndSkipsNonNullPrefix() {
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
        final List<String> absent = JoinEntityReadOps.checkJoinEntityPropNamesIfAbsent(dao, owners, List.of("orders"));
        assertEquals(List.of("orders"), absent);
        assertEquals(1, classCalls.get());
        // Each leading non-null owner is visited only twice (null-check + absent scan), not re-scanned during join-key validation.
        assertEquals(2, listReads[0]);
        assertEquals(2, listReads[1]);
    }

    @SuppressWarnings("unchecked")
    @Test
    void loadJoinEntitiesIfAbsentReusesOwnerSnapshotAndFiltersMissingOwners() throws SQLException {
        final CheckedValAddrUserDao checked = mock(CheckedValAddrUserDao.class, CALLS_REAL_METHODS);
        doReturn(ValAddrUser.class).when(checked).targetEntityClass();

        final UncheckedValAddrUserDao unchecked = mock(UncheckedValAddrUserDao.class, CALLS_REAL_METHODS);
        doReturn(ValAddrUser.class).when(unchecked).targetEntityClass();

        for (final JoinEntityReadOps<ValAddrUser, ?> dao : List.<JoinEntityReadOps<ValAddrUser, ?>> of(checked, unchecked)) {
            doNothing().when(dao).loadJoinEntities(anyCollection(), eq("orders"), any());

            // 1) The snapshot retains the original owners and is reused without a second list allocation.
            final ValAddrUser first = new ValAddrUser(1L, 10L);
            final List<ValAddrUser> source = new ArrayList<>(List.of(first, new ValAddrUser(2L, 20L)));
            final List<ValAddrUser> allAbsent = DaoUtil.snapshotJoinOwners(source);
            source.clear();
            assertSame(first, allAbsent.getFirst());
            dao.loadJoinEntitiesIfAbsent(allAbsent, "orders", List.of("id"));
            verify(dao).loadJoinEntities(same(allAbsent), eq("orders"), eq(List.of("id")));

            // 2) [present, absent, absent] -> filtered list contains [p2, p3].
            final ValAddrUser p1 = new ValAddrUser(1L, 10L);
            p1.setOrders(List.of());
            final ValAddrUser p2 = new ValAddrUser(2L, 20L);
            final ValAddrUser p3 = new ValAddrUser(3L, 30L);
            final List<ValAddrUser> presentFirst = List.of(p1, p2, p3);
            dao.loadJoinEntitiesIfAbsent(presentFirst, "orders", null);
            final ArgumentCaptor<Collection<ValAddrUser>> cap1 = ArgumentCaptor.forClass(Collection.class);
            verify(dao).loadJoinEntities(cap1.capture(), eq("orders"), isNull());
            assertNotSame(presentFirst, cap1.getValue());
            assertEquals(List.of(p2, p3), List.copyOf(cap1.getValue()));

            // 3) [absent, present, absent] -> backfills prefix [q1] and appends [q3].
            final ValAddrUser q1 = new ValAddrUser(10L, 100L);
            final ValAddrUser q2 = new ValAddrUser(20L, 200L);
            q2.setOrders(List.of());
            final ValAddrUser q3 = new ValAddrUser(30L, 300L);
            final List<ValAddrUser> presentMiddle = List.of(q1, q2, q3);
            final List<String> select = List.of("userId");
            dao.loadJoinEntitiesIfAbsent(presentMiddle, "orders", select);
            final ArgumentCaptor<Collection<ValAddrUser>> cap2 = ArgumentCaptor.forClass(Collection.class);
            verify(dao).loadJoinEntities(cap2.capture(), eq("orders"), eq(select));
            assertNotSame(presentMiddle, cap2.getValue());
            assertEquals(List.of(q1, q3), List.copyOf(cap2.getValue()));

            // 4) Non-List LinkedHashSet with mixed present/absent -> filtered ArrayList [s1, s3].
            final ValAddrUser s1 = new ValAddrUser(100L, 1000L);
            final ValAddrUser s2 = new ValAddrUser(200L, 2000L);
            s2.setOrders(List.of());
            final ValAddrUser s3 = new ValAddrUser(300L, 3000L);
            final Set<ValAddrUser> linkedSet = new LinkedHashSet<>(List.of(s1, s2, s3));
            final List<String> selectSet = List.of("id", "userId");
            dao.loadJoinEntitiesIfAbsent(linkedSet, "orders", selectSet);
            final ArgumentCaptor<Collection<ValAddrUser>> cap3 = ArgumentCaptor.forClass(Collection.class);
            verify(dao).loadJoinEntities(cap3.capture(), eq("orders"), eq(selectSet));
            assertEquals(List.of(s1, s3), List.copyOf(cap3.getValue()));
        }
    }

    @Table(name = "join_val_child")
    public static class NineElementJoinChild {
        @Id
        public long id;
        public long parentId;
    }

    @Table(name = "join_val_parent")
    public static class NineElementJoinParent {
        @Id
        public long id;
        @JoinedBy("id=parentId")
        public List<NineElementJoinChild> children;
    }

    public interface NineElementJoinParentDao extends CrudDao<NineElementJoinParent, Long, NineElementJoinParentDao>,
            CrudJoinEntityHelper<NineElementJoinParent, Long, NineElementJoinParentDao> {
    }

    @Test
    void joinArgumentValidationThrowsIllegalArgumentExceptionAtNineDistinctElementsWithNull() {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:join_val_nine_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        final NineElementJoinParentDao dao = JdbcUtil.createDao(NineElementJoinParentDao.class, ds);

        final List<Class<?>> twoClasses = Arrays.asList(NineElementJoinChild.class, null);
        assertThrows(IllegalArgumentException.class, () -> dao.list(null, twoClasses, Filters.alwaysTrue()));

        final List<Class<?>> nineClasses = Arrays.asList(NineElementJoinChild.class, String.class, Integer.class, Long.class, Double.class, Float.class,
                Short.class, Byte.class, null);
        assertThrows(IllegalArgumentException.class, () -> dao.list(null, nineClasses, Filters.alwaysTrue()));
        assertThrows(IllegalArgumentException.class, () -> dao.list(null, new LinkedHashSet<>(nineClasses), Filters.alwaysTrue()));

        final NineElementJoinParent parent = new NineElementJoinParent();
        parent.id = 1L;
        final List<String> twoNames = Arrays.asList("children", null);
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities(parent, twoNames));

        final List<String> nineNames = Arrays.asList("children", "p2", "p3", "p4", "p5", "p6", "p7", "p8", null);
        final Set<String> nineNameSet = new LinkedHashSet<>(nineNames);
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities(parent, nineNames));
        assertThrows(IllegalArgumentException.class, () -> dao.loadJoinEntities(parent, nineNameSet));
    }

    @Test
    void loadJoinEntitiesIfAbsent_MultiPropFallsBackToAllDiscoveredNamesWhenMetadataUnavailable() throws SQLException {
        final CheckedValAddrUserDao dao = mock(CheckedValAddrUserDao.class, CALLS_REAL_METHODS);
        final ValAddrUser owner = new ValAddrUser(1L, 10L);
        final List<String> propNames = List.of("orders", "address");
        final List<String> selection = List.of("id");

        doReturn(null).when(dao).targetDaoInterface();
        doReturn(ValAddrUser.class).when(dao).targetEntityClass();
        doReturn("val_addr_user").when(dao).targetTableName();
        doNothing().when(dao).loadJoinEntitiesIfAbsent(same(owner), any(String.class), eq(selection));

        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            joinInfo.when(() -> JoinInfo.getJoinEntityPropNamesByType(isNull(), eq(ValAddrUser.class), eq("val_addr_user"), eq(ValOrder.class)))
                    .thenReturn(propNames);

            dao.loadJoinEntitiesIfAbsent(owner, ValOrder.class, selection);
        }

        verify(dao).loadJoinEntitiesIfAbsent(same(owner), eq("orders"), eq(selection));
        verify(dao).loadJoinEntitiesIfAbsent(same(owner), eq("address"), eq(selection));

        // When metadata is available, only absent properties are loaded
        owner.setOrders(List.of());
        doReturn(CheckedValAddrUserDao.class).when(dao).targetDaoInterface();
        try (MockedStatic<JoinInfo> joinInfo = Mockito.mockStatic(JoinInfo.class)) {
            joinInfo.when(() -> JoinInfo.getJoinEntityPropNamesByType(eq(CheckedValAddrUserDao.class), eq(ValAddrUser.class), eq("val_addr_user"),
                    eq(ValOrder.class))).thenReturn(propNames);
            joinInfo.when(() -> JoinInfo.getEntityJoinInfo(eq(CheckedValAddrUserDao.class), eq(ValAddrUser.class), eq("val_addr_user")))
                    .thenReturn(Collections.emptyMap());

            dao.loadJoinEntitiesIfAbsent(owner, ValOrder.class, selection);
        }
        verify(dao, times(1)).loadJoinEntitiesIfAbsent(same(owner), eq("orders"), eq(selection));
        verify(dao, times(2)).loadJoinEntitiesIfAbsent(same(owner), eq("address"), eq(selection));
    }

    @Test
    void joinLoader_HandlesEmptyInputsAndIncompleteDaoMetadataWithoutError() throws SQLException {
        final CheckedValAddrUserDao dao = mock(CheckedValAddrUserDao.class);
        final ValAddrUser owner = new ValAddrUser(1L, 10L);

        // Null parent or empty class collections are no-ops
        JoinLoader.load(dao, null, List.of(ValOrder.class));
        JoinLoader.load(dao, owner, List.of());
        JoinLoader.load(dao, owner, null);
        JoinLoader.loadBatches(dao, List.of(), List.of(ValOrder.class), 2);
        JoinLoader.loadBatches(dao, List.of(owner), List.of(), 2);
        JoinLoader.loadBatches(dao, List.of(owner), null, 2);
        verify(dao, never()).loadJoinEntities(any(ValAddrUser.class), any(Class.class));
        verify(dao, never()).loadJoinEntities(anyCollection(), any(Class.class));

        // Missing DAO metadata skips checkKeys and still delegates per-class loads
        doReturn(null).when(dao).targetDaoInterface();
        doReturn(ValAddrUser.class).when(dao).targetEntityClass();
        doReturn("val_addr_user").when(dao).targetTableName();
        JoinLoader.load(dao, owner, BOTH_VAL_CLASSES);

        doReturn(CheckedValAddrUserDao.class).when(dao).targetDaoInterface();
        doReturn(null).when(dao).targetEntityClass();
        doReturn("val_addr_user").when(dao).targetTableName();
        JoinLoader.load(dao, owner, BOTH_VAL_CLASSES);

        doReturn(CheckedValAddrUserDao.class).when(dao).targetDaoInterface();
        doReturn(ValAddrUser.class).when(dao).targetEntityClass();
        doReturn(null).when(dao).targetTableName();
        JoinLoader.load(dao, owner, BOTH_VAL_CLASSES);

        verify(dao, times(3)).loadJoinEntities(same(owner), eq(ValOrder.class));
        verify(dao, times(3)).loadJoinEntities(same(owner), eq(ValAddress.class));
    }
}
