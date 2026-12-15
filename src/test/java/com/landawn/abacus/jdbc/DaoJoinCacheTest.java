package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicReference;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.Transactional;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.CrudJoinEntityHelper;
import com.landawn.abacus.jdbc.dao.ReadOnlyCrudDao;
import com.landawn.abacus.jdbc.dao.ReadOnlyCrudJoinEntityHelper;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudJoinEntityHelper;
import com.landawn.abacus.query.Filters;

@Tag("2025")
@Tag("integration")
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class DaoJoinCacheTest {
    @Table(name = "jc_parent")
    public static class Parent {
        @Id
        public long id;
        @JoinedBy("id=parentId")
        public List<Child> children;
        @JoinedBy("id=DaoJoinCacheTest$Link.parentId, DaoJoinCacheTest$Link.childId=id")
        public List<Child> linked;
    }

    // Default key serializers must skip an application argument with transient state.
    public static final class TransientParent extends Parent {
        public transient long marker = 1L;
    }

    @Table(name = "jc_child")
    public static final class Child {
        @Id
        public long id;
        public long parentId;
    }

    @Table(name = "jc_link")
    public static final class Link {
        @Id
        public long parentId;
        public long childId;
    }

    public interface Parents extends CrudDao<Parent, Long, Parents>, CrudJoinEntityHelper<Parent, Long, Parents> {
    }

    public interface UncheckedParents extends UncheckedCrudDao<Parent, Long, UncheckedParents>, UncheckedCrudJoinEntityHelper<Parent, Long, UncheckedParents> {
    }

    @CacheResult(enabled = true, filter = "get.*")
    public interface SharedParents extends ReadOnlyCrudDao<Parent, Long, SharedParents>, ReadOnlyCrudJoinEntityHelper<Parent, Long, SharedParents> {
    }

    @CacheResult(enabled = true, filter = "get.*")
    public interface ForwardingReads<S extends ForwardingReads<S>> extends ReadOnlyCrudDao<Parent, Long, S>, ReadOnlyCrudJoinEntityHelper<Parent, Long, S> {
        @Override
        @Transactional(propagation = Propagation.SUPPORTS)
        default Parent getOrNull(final Long id, final boolean all) throws SQLException {
            return ReadOnlyCrudJoinEntityHelper.super.getOrNull(id, all);
        }

        default Parent inspectWithChildren(final Long id) throws SQLException {
            return ReadOnlyCrudJoinEntityHelper.super.getOrNull(id, true);
        }
    }

    public interface InheritedReads extends ForwardingReads<InheritedReads> {
    }

    public interface ExplicitQuery extends ReadOnlyCrudDao<Parent, Long, ExplicitQuery>, ReadOnlyCrudJoinEntityHelper<Parent, Long, ExplicitQuery> {
        @Override
        @Query("SELECT id FROM jc_parent WHERE id = ? AND ?")
        @CacheResult(enabled = true)
        Parent getOrNull(Long id, boolean all) throws SQLException;
    }

    private record DeleteExecutor(Executor worker, boolean delete) implements Executor {
        @Override
        public void execute(final Runnable command) {
            worker.execute(command);
        }
    }

    @SuppressWarnings("deprecation")
    public interface ForwardingDeletes extends CrudDao<Parent, Long, ForwardingDeletes>, CrudJoinEntityHelper<Parent, Long, ForwardingDeletes> {
        @Override
        @Transactional(propagation = Propagation.SUPPORTS)
        default int deleteJoinEntities(final Parent entity, final Collection<String> names, final Executor executor) throws SQLException {
            // The caller's executor can have additional behavior unrelated to the actual join delete.
            if (!CompletableFuture.supplyAsync(((DeleteExecutor) executor)::delete, executor).join()) {
                return 0;
            }
            return CrudJoinEntityHelper.super.deleteJoinEntities(entity, names, executor);
        }
    }

    public interface Children extends CrudDao<Child, Long, Children> {
    }

    public interface Links extends CrudDao<Link, Long, Links> {
    }

    private record CheckingExecutor(Executor worker, Children children, Links links, boolean openScope) implements Executor {
        @Override
        public void execute(final Runnable operation) {
            worker.execute(operation);
        }
    }

    public interface OtherHelpers extends CrudDao<Parent, Long, OtherHelpers>, CrudJoinEntityHelper<Parent, Long, OtherHelpers> {
        default int runWithOtherDao(final com.landawn.abacus.util.Throwables.Supplier<Integer, SQLException> operation) throws SQLException {
            return operation.get();
        }
    }

    @SuppressWarnings("deprecation")
    public interface DirectHelpers extends CrudDao<Parent, Long, DirectHelpers>, CrudJoinEntityHelper<Parent, Long, DirectHelpers> {
        @Override
        default int deleteJoinEntities(final Parent row, final Collection<String> names, final Executor worker) throws SQLException {
            final CheckingExecutor check = (CheckingExecutor) worker;
            try (var scope = check.openScope() ? JdbcUtil.openDaoCacheScope() : null) {
                assertTrue(check.children().get(10L).isPresent());
                assertTrue(check.links().get(1L).isPresent());
                final int deleted = CrudJoinEntityHelper.super.deleteJoinEntities(row, names, worker);
                // The caller can inspect the result before returning from the override.
                assertTrue(check.children().get(10L).isEmpty());
                assertTrue(check.links().get(1L).isEmpty());
                return deleted;
            }
        }

        default int deleteChildren(final Parent row, final Executor worker) throws SQLException {
            return CrudJoinEntityHelper.super.deleteJoinEntities(row, List.of("children"), worker);
        }

        default int removeChildren(final List<Parent> rows, final Executor worker) throws SQLException {
            return CrudJoinEntityHelper.super.deleteJoinEntities(rows, List.of("children"), worker);
        }

        default int removeViaOther(final OtherHelpers other, final Parent row, final Executor worker) throws SQLException {
            return other.runWithOtherDao(() -> CrudJoinEntityHelper.super.deleteJoinEntities(row, List.of("children"), worker));
        }
    }

    @Table("jc_child")
    public static class Node {
        @Id
        public long id;
        public long parentId;
        @JoinedBy("id=parentId")
        public List<Node> children;
    }

    public interface Nodes extends CrudDao<Node, Long, Nodes>, CrudJoinEntityHelper<Node, Long, Nodes> {
        @SuppressWarnings("deprecation")
        default int deleteChildren(final Node parent, final Executor worker) throws SQLException {
            final int count = CrudJoinEntityHelper.super.deleteJoinEntities(parent, List.of("children"), worker);
            assertTrue(get(10L).isEmpty(), "The child can belong to the same table as its parent");
            return count;
        }
    }

    private final JdbcDataSource source = new JdbcDataSource();
    private Connection keeper;
    private Parents parents;
    private UncheckedParents unchecked;
    private Children children;
    private Links links;

    @BeforeAll
    void createDatabase() throws SQLException {
        source.setURL("jdbc:h2:mem:join_cache_" + UUID.randomUUID());
        keeper = source.getConnection();
        try (Statement statement = keeper.createStatement()) {
            statement.execute("CREATE TABLE jc_parent (id BIGINT PRIMARY KEY)");
            statement.execute("CREATE TABLE jc_child (id BIGINT PRIMARY KEY, parent_id BIGINT)");
            statement.execute("CREATE SCHEMA archive");
            statement.execute("CREATE TABLE archive.jc_child (id BIGINT PRIMARY KEY, parent_id BIGINT)");
            statement.execute("INSERT INTO archive.jc_child VALUES (10, 2)");
            statement.execute("CREATE TABLE jc_link (parent_id BIGINT PRIMARY KEY, child_id BIGINT REFERENCES jc_child(id) ON DELETE CASCADE)");
            statement.execute("INSERT INTO jc_parent VALUES (1), (2)");
        }
        parents = JdbcUtil.createDao(Parents.class, source);
        unchecked = JdbcUtil.createDao(UncheckedParents.class, source);
        children = JdbcUtil.createDao(Children.class, source);
        links = JdbcUtil.createDao(Links.class, source);
    }

    @AfterAll
    void closeDatabase() throws SQLException {
        keeper.close();
    }

    @BeforeEach
    void seed() throws SQLException {
        try (Statement statement = keeper.createStatement()) {
            statement.executeUpdate("DELETE FROM jc_child");
            statement.executeUpdate("INSERT INTO jc_child VALUES (10, 1), (20, 2)");
            statement.executeUpdate("INSERT INTO jc_link VALUES (1, 10), (2, 20)");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "single", "singleton", "batch", "type", "parallel", "commit", "rollback", "spring" })
    @SuppressWarnings("deprecation")
    void deletingThroughTheParentInvalidatesChildReadsInEveryActiveScope(final String mode) throws SQLException {
        final Map<String, Object> outer = new HashMap<>();
        outer.put("other#unrelated#id#args", 1);
        final boolean rollback = mode.equals("rollback");
        try (var scope = JdbcUtil.openDaoCacheScope(Jdbc.DaoCache.createByMap(outer))) {
            final Parent one = parents.get(1L).get();
            final Parent two = parents.get(2L).get();
            assertTrue(children.get(10L).isPresent());
            assertTrue(links.get(1L).isPresent());
            assertTrue(outer.keySet().stream().anyMatch(key -> key.contains("#jc_child#")));
            try (var pool = new Jdbc.DefaultDaoCache(16, 0);
                 var nested = JdbcUtil.openDaoCacheScope(pool)) {
                assertTrue(children.get(10L).isPresent());
                switch (mode) {
                    case "single" -> assertEquals(1, parents.deleteJoinEntities(one, "children"));
                    case "singleton" -> assertEquals(1, unchecked.deleteJoinEntities(List.of(one), "children"));
                    case "batch" -> assertEquals(2, parents.deleteJoinEntities(List.of(one, two), "children"));
                    case "type" -> assertEquals(1, unchecked.deleteJoinEntities(one, Child.class));
                    case "parallel" -> {
                        try (var workers = Executors.newSingleThreadExecutor()) {
                            assertEquals(1, parents.deleteJoinEntities(one, List.of("children"), workers));
                        }
                    }
                    case "commit", "rollback" -> {
                        try (var transaction = JdbcUtil.beginTransaction(source)) {
                            assertEquals(1, parents.deleteJoinEntities(one, "children"));
                            assertTrue(children.get(10L).isEmpty());
                            assertTrue(outer.keySet().stream().anyMatch(key -> key.contains("#jc_child#")), "Eviction waits for commit");
                            if (!rollback) {
                                transaction.commit();
                            }
                        }
                    }
                    case "spring" -> new TransactionTemplate(new DataSourceTransactionManager(source))
                            .executeWithoutResult(status -> assertEquals(1, unchecked.deleteJoinEntities(one, "children")));
                    default -> throw new AssertionError(mode);
                }
                assertEquals(rollback, children.get(10L).isPresent());
            }
            assertEquals(rollback, children.get(10L).isPresent());
            assertEquals(rollback, links.get(1L).isPresent(), "A direct delete can cascade to a known junction too");
            assertEquals(!mode.equals("batch"), children.get(20L).isPresent());
            assertEquals(1, outer.get("other#unrelated#id#args"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    @SuppressWarnings("deprecation")
    void workerDeleteAfterSpringCompletionStillInvalidatesTheCallingScope(final boolean rollback) throws SQLException {
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final Map<String, Object> outer = new HashMap<>();
        try (var cache = JdbcUtil.openDaoCacheScope(Jdbc.DaoCache.createByMap(outer));
             var workers = Executors.newSingleThreadExecutor()) {
            final Parent parent = parents.get(1L).get();
            assertTrue(children.get(10L).isPresent());
            assertTrue(links.get(1L).isPresent());
            assertTrue(outer.keySet().stream().anyMatch(key -> key.contains("#jc_child#")));
            new TransactionTemplate(new DataSourceTransactionManager(source)).executeWithoutResult(status -> {
                TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                    @Override
                    public void afterCompletion(final int completion) {
                        try {
                            assertEquals(rollback ? STATUS_ROLLED_BACK : STATUS_COMMITTED, completion);
                            assertEquals(1, rollback ? unchecked.deleteJoinEntities(List.of(parent), List.of("children"), workers)
                                    : parents.deleteJoinEntities(parent, List.of("children"), workers));
                        } catch (final Throwable e) {
                            // Spring logs callback failures without propagating them to the test.
                            failure.set(e);
                        }
                    }
                });
                if (rollback) {
                    status.setRollbackOnly();
                }
            });
            assertNull(failure.get());
            assertTrue(children.get(10L).isEmpty());
            assertTrue(links.get(1L).isEmpty());
            assertTrue(children.get(20L).isPresent());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    @SuppressWarnings("deprecation")
    void anActiveTransactionRefreshesOnlyTheInlinePropertyDelete(final boolean spring) throws SQLException {
        final Jdbc.DaoCache custom = Mockito.mock(Jdbc.DaoCache.class);
        final Executor unused = task -> {
            throw new AssertionError("A transactional join DELETE must use the caller's connection");
        };
        final Parent parent = parents.get(1L).get();
        try (var cache = JdbcUtil.openDaoCacheScope(custom)) {
            if (spring) {
                new TransactionTemplate(new DataSourceTransactionManager(source))
                        .executeWithoutResult(status -> assertEquals(1, unchecked.deleteJoinEntities(parent, List.of("children"), unused)));
            } else {
                try (var transaction = JdbcUtil.beginTransaction(source)) {
                    assertEquals(1, parents.deleteJoinEntities(parent, List.of("children"), unused));
                    transaction.commit();
                }
            }
        }
        // Spring refreshes immediately and on commit. A JdbcUtil transaction only refreshes on commit.
        Mockito.verify(custom, Mockito.times(spring ? 2 : 1))
                .update(Mockito.contains("#jc_child#"), Mockito.eq(1), Mockito.any(), Mockito.any(), Mockito.any());
        Mockito.verify(custom, Mockito.never())
                .update(Mockito.contains("#jc_child#"), Mockito.any(), Mockito.any(), Mockito.argThat(args -> args.length == 3), Mockito.any());
    }

    @Test
    @SuppressWarnings("deprecation")
    void aFailureAfterSubmissionPreservesTheExecutorArgumentAndInvalidatesTheDeletedRows() throws SQLException {
        final Jdbc.DaoCache custom = Mockito.mock(Jdbc.DaoCache.class);
        final RejectedExecutionException rejected = new RejectedExecutionException();
        try (var cache = JdbcUtil.openDaoCacheScope();
             var worker = Executors.newSingleThreadExecutor()) {
            final Parent parent = parents.get(1L).get();
            assertTrue(children.get(10L).isPresent());
            assertTrue(links.get(1L).isPresent());
            final Executor executor = task -> {
                CompletableFuture.runAsync(task, worker).join();
                throw rejected;
            };
            try (var nested = JdbcUtil.openDaoCacheScope(custom)) {
                assertSame(rejected, assertThrows(RejectedExecutionException.class, () -> parents.deleteJoinEntities(parent, List.of("children"), executor)));
            }
            Mockito.verify(custom)
                    .update(Mockito.contains("#jc_child#"), Mockito.isNull(), Mockito.same(parents), Mockito.argThat(args -> args[2] == executor),
                            Mockito.any());
            assertTrue(children.get(10L).isEmpty());
            assertTrue(links.get(1L).isEmpty());
        }
    }

    @Test
    void invalidationIgnoresCaseButKeepsQualifiedTablesSeparate() throws SQLException {
        final Children upper = JdbcUtil.createDao(Children.class, source, JdbcUtil.DaoCreationOptions.builder().targetTableName("JC_CHILD").build());
        final Children archive = JdbcUtil.createDao(Children.class, source, JdbcUtil.DaoCreationOptions.builder().targetTableName("archive.jc_child").build());
        final Map<String, Object> entries = new HashMap<>();
        try (var cache = JdbcUtil.openDaoCacheScope(Jdbc.DaoCache.createByMap(entries))) {
            assertEquals(2, archive.get(10L).get().parentId);
            assertEquals(1, upper.get(10L).get().parentId);
            final String key = entries.keySet().stream().filter(k -> k.contains("#archive.jc_child#")).findFirst().orElseThrow();
            final Object cached = entries.get(key);
            assertEquals(1, parents.deleteJoinEntities(parents.get(1L).get(), "children"));
            assertTrue(upper.get(10L).isEmpty());
            // A read can return a copy. Check the cache entry itself for spurious eviction.
            assertSame(cached, entries.get(key));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void eachTableReceivesTheSameCustomKeySuffixAfterCommit(final boolean transientArgument) throws SQLException {
        final Jdbc.DaoCache custom = Mockito.mock(Jdbc.DaoCache.class);
        final List<String> keys = new ArrayList<>();
        final Parent parent = transientArgument ? new TransientParent() : new Parent();
        parent.id = 1L;
        // The override names the parent only. The join plan derives the target and junction from their own mappings.
        final Parents routed = JdbcUtil.createDao(Parents.class, source, JdbcUtil.DaoCreationOptions.builder().targetTableName("\"parent#%\"").build());
        Mockito.doAnswer(call -> {
            keys.add(call.getArgument(0));
            return null;
        }).when(custom).update(Mockito.anyString(), Mockito.eq(1), Mockito.same(routed), Mockito.eq(new Object[] { parent, "children" }), Mockito.notNull());

        try (var scope = JdbcUtil.openDaoCacheScope(custom);
             var transaction = JdbcUtil.beginTransaction(source)) {
            assertEquals(1, routed.deleteJoinEntities(parent, "children"));
            assertTrue(keys.isEmpty());
            transaction.commit();
        }
        assertEquals(3, keys.size());
        final String parentKey = keys.getFirst();
        assertTrue(parentKey.contains("#\"parent%23%25\"#"), parentKey);
        assertEquals(transientArgument, parentKey.endsWith("#"), parentKey);
        assertTrue(keys.contains(parentKey.replace("#\"parent%23%25\"#", "#jc_child#")));
        assertTrue(keys.contains(parentKey.replace("#\"parent%23%25\"#", "#jc_link#")));
    }

    @Test
    void failingCacheCannotPreventInvalidationOfOtherTablesOrScopes() throws SQLException {
        final Jdbc.DaoCache custom = Mockito.mock(Jdbc.DaoCache.class);
        final IllegalStateException failure = new IllegalStateException("source cache failed");
        Mockito.doThrow(failure).when(custom).update(Mockito.contains("#jc_parent#"), Mockito.any(), Mockito.any(), Mockito.any(), Mockito.any());
        try (var outer = JdbcUtil.openDaoCacheScope()) {
            final Parent parent = parents.get(1L).get();
            assertTrue(children.get(10L).isPresent());
            assertTrue(links.get(1L).isPresent());
            try (var inner = JdbcUtil.openDaoCacheScope(custom)) {
                assertSame(failure, assertThrows(IllegalStateException.class, () -> parents.deleteJoinEntities(parent, "children")));
            }
            assertTrue(children.get(10L).isEmpty());
            assertTrue(links.get(1L).isEmpty());
        }
        Mockito.verify(custom).update(Mockito.contains("#jc_child#"), Mockito.eq(1), Mockito.same(parents), Mockito.any(), Mockito.any());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void junctionDeleteAlsoEvictsLinksRemovedByCascade(final boolean batch) throws SQLException {
        try (var scope = JdbcUtil.openDaoCacheScope()) {
            assertTrue(links.get(1L).isPresent());
            assertTrue(children.get(10L).isPresent());
            final Parent one = parents.get(1L).get();
            if (batch) {
                assertEquals(2, unchecked.deleteJoinEntities(List.of(one, parents.get(2L).get()), "linked"));
            } else {
                assertEquals(1, parents.deleteJoinEntities(one, "linked"));
            }
            assertTrue(links.get(1L).isEmpty());
            assertTrue(children.get(10L).isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "get", "getOrNull", "batchGet", "list", "first", "only" })
    void aChildWriteCannotLeaveAnOldJoinedResultUnderTheParentKey(final String method) throws SQLException {
        try (var scope = JdbcUtil.openDaoCacheScope()) {
            assertEquals(1, joined(method).children.size());
            assertEquals(1, children.deleteById(10L));
            assertTrue(joined(method).children.isEmpty());
        }
    }

    private Parent joined(final String method) throws SQLException {
        return switch (method) {
            case "get" -> parents.get(1L, true).get();
            case "getOrNull" -> unchecked.getOrNull(1L, Child.class);
            case "batchGet" -> parents.batchGet(List.of(1L), null, true, 1).getFirst();
            case "list" -> parents.list(null, true, Filters.eq("id", 1L)).getFirst();
            case "first" -> unchecked.findFirst(null, true, Filters.eq("id", 1L)).get();
            case "only" -> parents.findOnlyOne(null, List.of(Child.class), Filters.eq("id", 1L)).get();
            default -> throw new AssertionError(method);
        };
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    @SuppressWarnings("deprecation")
    void forwardingDefaultsInvalidateTheCallerOnlyWhenTheySubmitJoinDeletes(final boolean delete) throws SQLException {
        final ForwardingDeletes dao = JdbcUtil.createDao(ForwardingDeletes.class, source);
        final Map<String, Object> entries = new HashMap<>();
        try (var scope = JdbcUtil.openDaoCacheScope(Jdbc.DaoCache.createByMap(entries));
             var pool = Executors.newSingleThreadExecutor()) {
            final Parent parent = dao.getOrNull(1L);
            assertTrue(children.get(10L).isPresent());
            assertTrue(links.get(1L).isPresent());
            final String childKey = entries.keySet().stream().filter(key -> key.contains("#jc_child#")).findFirst().orElseThrow();
            final String linkKey = entries.keySet().stream().filter(key -> key.contains("#jc_link#")).findFirst().orElseThrow();
            assertEquals(delete ? 1 : 0, dao.deleteJoinEntities(parent, List.of("children"), new DeleteExecutor(pool, delete)));
            assertEquals(!delete, entries.containsKey(childKey));
            assertEquals(!delete, entries.containsKey(linkKey));
            assertEquals(delete, children.get(10L).isEmpty());
            assertEquals(delete, links.get(1L).isEmpty());
        }
    }

    @ParameterizedTest
    @CsvSource({ "true,false", "true,true", "false,true", "false,false" })
    void workerResultsAreVisibleBeforeTheForwardingDefaultReturns(final boolean outer, final boolean inner) throws SQLException {
        final DirectHelpers dao = JdbcUtil.createDao(DirectHelpers.class, source);
        try (var scope = outer ? JdbcUtil.openDaoCacheScope() : null;
             var pool = Executors.newSingleThreadExecutor()) {
            final Parent row = dao.getOrNull(1L);
            assertTrue(children.get(10L).isPresent());
            assertTrue(links.get(1L).isPresent());
            assertEquals(1, dao.deleteJoinEntities(row, List.of("children"), new CheckingExecutor(pool, children, links, inner)));
            assertTrue(children.get(10L).isEmpty());
            assertTrue(links.get(1L).isEmpty());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "single", "batch", "nested" })
    void customNamedDefaultsCanDelegateDirectlyToTheExecutorHelper(final String mode) throws SQLException {
        final DirectHelpers dao = JdbcUtil.createDao(DirectHelpers.class, source);
        try (var scope = JdbcUtil.openDaoCacheScope();
             var pool = Executors.newSingleThreadExecutor()) {
            final Parent row = dao.getOrNull(1L);
            assertTrue(children.get(10L).isPresent());
            assertTrue(links.get(1L).isPresent());
            assertEquals(1, switch (mode) {
                case "single" -> dao.deleteChildren(row, pool);
                case "batch" -> dao.removeChildren(List.of(row), pool);
                default -> dao.removeViaOther(JdbcUtil.createDao(OtherHelpers.class, source), row, pool);
            });
            assertTrue(children.get(10L).isEmpty());
            assertTrue(links.get(1L).isEmpty());
        }
    }

    @Test
    void aSelfJoinWorkerAlsoInvalidatesTheSourceBeforeTheDefaultResumes() throws SQLException {
        try (Statement statement = keeper.createStatement()) {
            statement.executeUpdate("UPDATE jc_child SET parent_id = 20 WHERE id = 10");
        }
        final Nodes nodes = JdbcUtil.createDao(Nodes.class, source);
        try (var scope = JdbcUtil.openDaoCacheScope();
             var pool = Executors.newSingleThreadExecutor()) {
            assertTrue(nodes.get(10L).isPresent());
            assertEquals(1, nodes.deleteChildren(nodes.getOrNull(20L), pool));
        }
    }

    @Test
    void deletingASelfJoinRefreshesEachCacheOnlyOnceForTheSharedTable() throws SQLException {
        final Nodes nodes = JdbcUtil.createDao(Nodes.class, source);
        final Node parent = new Node();
        parent.id = 1L;
        final Jdbc.DaoCache custom = Mockito.mock(Jdbc.DaoCache.class);
        try (var scope = JdbcUtil.openDaoCacheScope()) {
            assertTrue(nodes.get(10L).isPresent());
            try (var inner = JdbcUtil.openDaoCacheScope(custom)) {
                assertEquals(1, nodes.deleteJoinEntities(parent, "children"));
            }
            assertTrue(nodes.get(10L).isEmpty());
            assertTrue(nodes.get(20L).isPresent());
        }
        Mockito.verify(custom).update(Mockito.contains("#jc_child#"), Mockito.eq(1), Mockito.same(nodes), Mockito.any(), Mockito.any());
    }

    @Test
    @SuppressWarnings("deprecation")
    void workerCompletionUsesTheSubmittedPropertyIfAnExecutorEditsTheSelection() throws SQLException {
        final List<String> selected = new ArrayList<>(List.of("children"));
        try (var scope = JdbcUtil.openDaoCacheScope();
             var pool = Executors.newSingleThreadExecutor()) {
            final Parent row = parents.getOrNull(1L);
            assertTrue(children.get(10L).isPresent());
            assertEquals(1, parents.deleteJoinEntities(row, selected, task -> {
                CompletableFuture.runAsync(task, pool).join();
                selected.set(0, "changedAfterSubmission");
            }));
            assertTrue(children.get(10L).isEmpty());
        }
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void forwardingDefaultPreservesCacheAndSubmissionFailuresAfterWorkerCommit(final boolean reject, final boolean fatal) throws SQLException {
        final DirectHelpers dao = JdbcUtil.createDao(DirectHelpers.class, source);
        final Jdbc.DaoCache custom = Mockito.mock(Jdbc.DaoCache.class);
        final RejectedExecutionException rejected = new RejectedExecutionException();
        final Throwable cacheFailure = fatal ? new StackOverflowError("recursive cache update") : new IllegalStateException("update failed");
        final Integer count = reject ? null : 1;
        Mockito.doThrow(cacheFailure).when(custom).update(Mockito.contains("#jc_child#"), Mockito.eq(count), Mockito.same(dao), Mockito.any(), Mockito.any());

        try (var scope = JdbcUtil.openDaoCacheScope();
             var pool = Executors.newSingleThreadExecutor()) {
            final Parent row = dao.getOrNull(1L);
            assertTrue(children.get(10L).isPresent());
            assertTrue(links.get(1L).isPresent());
            final Executor worker = task -> {
                CompletableFuture.runAsync(task, pool).join();
                if (reject) {
                    throw rejected;
                }
            };
            // A fatal cache error takes precedence over an executor rejection.
            final Throwable primary = reject && !fatal ? rejected : cacheFailure;
            try (var inner = JdbcUtil.openDaoCacheScope(custom)) {
                assertSame(primary, assertThrows(primary.getClass(), () -> dao.deleteChildren(row, worker)));
            }
            if (reject) {
                assertTrue(List.of(primary.getSuppressed()).contains(fatal ? rejected : cacheFailure));
            }
            // The worker committed before either failure. Other caches still need the invalidation.
            assertTrue(children.get(10L).isEmpty());
            assertTrue(links.get(1L).isEmpty());
            Mockito.verify(custom)
                    .update(Mockito.contains("#jc_link#"), Mockito.eq(count), Mockito.same(dao), Mockito.argThat(args -> args[1] == worker), Mockito.any());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void directCallsFromCustomNamedHelpersNeverFillCachedParents(final boolean scoped) throws SQLException {
        final InheritedReads dao = JdbcUtil.createDao(InheritedReads.class, source,
                JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
        try (var scope = scoped ? JdbcUtil.openDaoCacheScope() : null) {
            final Parent plain = dao.getOrNull(1L);
            final Parent joined = dao.inspectWithChildren(1L);
            assertNotSame(plain, joined);
            assertNull(plain.children);
            assertEquals(1, joined.children.size());
            assertEquals(1, children.deleteById(10L));
            assertTrue(dao.inspectWithChildren(1L).children.isEmpty());
            assertSame(plain, dao.getOrNull(1L));
        }
    }

    @Test
    void aQueryWithTheSignatureOfAJoinMethodUsesItsOwnCachingPolicy() throws SQLException {
        final ExplicitQuery dao = JdbcUtil.createDao(ExplicitQuery.class, source,
                JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
        final Parent first = dao.getOrNull(1L, true);
        assertEquals(1L, first.id);
        assertNull(first.children);
        assertSame(first, dao.getOrNull(1L, true));
    }

    @ParameterizedTest
    @CsvSource({ "false, false", "true, false", "false, true", "true, true" })
    void loadingAssociationsDoesNotMutateAnInstanceSharedByOrdinaryReads(final boolean scoped, final boolean forwarding) throws SQLException {
        if (forwarding) {
            verifyIndependentParents(InheritedReads.class, scoped);
        } else {
            verifyIndependentParents(SharedParents.class, scoped);
        }
    }

    private <D extends ReadOnlyCrudDao<Parent, Long, D> & ReadOnlyCrudJoinEntityHelper<Parent, Long, D>> void verifyIndependentParents(final Class<D> daoClass,
            final boolean scoped) throws SQLException {
        final D shared = JdbcUtil.createDao(daoClass, source, JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
        final ReadOnlyCrudJoinEntityHelper<Parent, Long, D> joins = shared;
        try (var scope = scoped ? JdbcUtil.openDaoCacheScope() : null) {
            final Parent plain = shared.getOrNull(1L);
            final Parent withChildren = joins.getOrNull(1L, true);
            assertEquals(1, withChildren.children.size());
            assertNotSame(plain, withChildren);
            assertNull(plain.children);
            assertEquals(1, children.deleteById(10L));
            assertTrue(joins.getOrNull(1L, true).children.isEmpty());
            assertSame(plain, joins.getOrNull(1L, false));
        }
    }
}
