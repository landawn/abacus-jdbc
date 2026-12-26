package com.landawn.abacus.jdbc;

import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerFailingOn;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.atLeastOnce;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.sql.Blob;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.AbstractCollection;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.config.ConfigurableBeanFactory;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.Handler;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.DaoBase;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;
import com.landawn.abacus.jdbc.dao.ReadOnlyCrudDao;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.Seq;
import com.landawn.abacus.util.Throwables;
import com.landawn.abacus.util.Tuple.Tuple3;
import com.landawn.abacus.util.stream.IntStream;
import com.landawn.abacus.util.stream.Stream;

class DaoImplHandlerTest extends TestBase {
    private HandlerDao dao;
    private DataSource dataSource;

    @BeforeEach
    void createDao() throws SQLException {
        dataSource = mock(DataSource.class);
        final Connection connection = mock(Connection.class);
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        when(dataSource.getConnection()).thenReturn(connection);
        when(connection.getMetaData()).thenReturn(metadata);
        when(metadata.getDatabaseProductName()).thenReturn("H2");
        when(metadata.getDatabaseProductVersion()).thenReturn("2");
        dao = JdbcUtil.createDao(HandlerDao.class, dataSource);
    }

    @Test
    void nestedInvocationSkipsExternalOnlyHandlerAndUnwindsInReverseOrder() {
        final Invocation invocation = new Invocation();

        assertEquals("ok", dao.outer(invocation));
        assertEquals(
                List.of("first.before.outer", "external.before.outer", "last.before.outer", "body.outer", "first.before.inner", "last.before.inner",
                        "body.inner", "last.after.inner:ok", "first.after.inner:ok", "last.after.outer:ok", "external.after.outer:ok", "first.after.outer:ok"),
                invocation.events);
    }

    @ParameterizedTest
    @CsvSource({ "first,false", "first,true", "last,false", "last,true" })
    void beforeFailureUnwindsOnlyHandlersWhoseBeforeSucceeded(final String failingHandler, final boolean nested) {
        final Invocation invocation = new Invocation();
        invocation.beforeFailureHandler = failingHandler;
        invocation.primary = new IllegalStateException("before failed");

        assertSame(invocation.primary, assertThrows(IllegalStateException.class, () -> invoke(nested, invocation)));
        assertFalse(invocation.events.contains("body.inner"));
        assertFalse(invocation.events.contains("last.after.inner:null"));
        assertEquals(failingHandler.equals("last"), invocation.events.contains("first.after.inner:null"));
        if (nested) {
            assertEquals(List.of("last.after.outer:null", "external.after.outer:null", "first.after.outer:null"),
                    invocation.events.subList(invocation.events.size() - 3, invocation.events.size()));
        } else {
            assertEquals(failingHandler.equals("last"), invocation.events.contains("external.after.inner:null"));
        }
        assertExternalHandlerRestored();
    }

    @ParameterizedTest(name = "methodFailure={0}, sharedCleanupFailure={1}")
    @CsvSource({ "false,false,false", "false,false,true", "false,true,false", "false,true,true", "true,false,false", "true,false,true", "true,true,false",
            "true,true,true" })
    void afterFailuresKeepPrimaryAndSuppressDistinctCleanupFailures(final boolean methodFailure, final boolean sharedCleanupFailure, final boolean nested) {
        final Invocation invocation = new Invocation();
        invocation.primary = methodFailure ? new IllegalStateException("method failed") : null;
        invocation.lastAfterFailure = new IllegalStateException("last cleanup failed");
        invocation.firstAfterFailure = sharedCleanupFailure ? invocation.lastAfterFailure : new IllegalStateException("first cleanup failed");

        final IllegalStateException thrown = assertThrows(IllegalStateException.class, () -> invoke(nested, invocation));

        assertSame(methodFailure ? invocation.primary : invocation.lastAfterFailure, thrown);
        assertArrayEquals(methodFailure ? new Throwable[] { invocation.lastAfterFailure }
                : sharedCleanupFailure ? new Throwable[0] : new Throwable[] { invocation.firstAfterFailure }, thrown.getSuppressed());
        assertArrayEquals(sharedCleanupFailure ? new Throwable[0] : new Throwable[] { invocation.firstAfterFailure },
                invocation.lastAfterFailure.getSuppressed());
        final String result = methodFailure ? "null" : "ok";
        assertTrue(invocation.events.contains("last.after.inner:" + result));
        assertTrue(invocation.events.contains("first.after.inner:" + result));
        assertExternalHandlerRestored();
    }

    @Test
    void nestedBeforeFailureRetainsCleanupFailure() {
        final Invocation invocation = new Invocation();
        invocation.beforeFailureHandler = "last";
        invocation.primary = new IllegalStateException("before failed");
        invocation.firstAfterFailure = new IllegalStateException("cleanup failed");

        assertSame(invocation.primary, assertThrows(IllegalStateException.class, () -> dao.outer(invocation)));
        assertArrayEquals(new Throwable[] { invocation.firstAfterFailure }, invocation.primary.getSuppressed());
        assertExternalHandlerRestored();
    }

    @Test
    void unresolvedQualifierIsRejectedAtDaoCreation() {
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(MissingHandlerDao.class, dataSource));
        assertTrue(failure.getMessage().contains("No handler found"), failure::getMessage);
        assertTrue(failure.getMessage().contains("unhandled"), failure::getMessage);
    }

    public interface MissingHandlerDao extends CrudDao<Entity, Long, MissingHandlerDao> {
        @Handler(qualifier = "missingDaoHandlerForTest")
        default void unhandled() {
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void loggingAHandlerFailureCannotPreventOtherHandlersFromUnwinding(final boolean before) {
        final Invocation invocation = new Invocation();
        final IllegalStateException primary = new IllegalStateException("handler failed");
        if (before) {
            invocation.beforeFailureHandler = "last";
            invocation.primary = primary;
        } else {
            invocation.lastAfterFailure = primary;
        }
        final AtomicInteger failures = new AtomicInteger();
        withLoggerFailingOn(HandlerDao.class, "Dao handler " + (before ? "beforeInvoke" : "afterInvoke") + " failed", failures,
                () -> assertSame(primary, assertThrows(IllegalStateException.class, () -> dao.inner(invocation))));

        assertEquals(1, failures.get());
        assertEquals(1, primary.getSuppressed().length);
        final String result = before ? "null" : "ok";
        assertEquals(List.of("external.after.inner:" + result, "first.after.inner:" + result),
                invocation.events.subList(invocation.events.size() - 2, invocation.events.size()));
        assertExternalHandlerRestored();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void rethrowingTheMethodFailureFromEitherHandlerKeepsOtherFailuresAcyclic(final boolean first) {
        final Invocation invocation = new Invocation();
        invocation.primary = new IllegalStateException("method failed");
        final IllegalStateException cleanup = new IllegalStateException("other cleanup failed");
        invocation.firstAfterFailure = first ? invocation.primary : cleanup;
        invocation.lastAfterFailure = first ? cleanup : invocation.primary;

        assertSame(invocation.primary, assertThrows(IllegalStateException.class, () -> dao.inner(invocation)));
        assertArrayEquals(new Throwable[] { cleanup }, invocation.primary.getSuppressed());
        assertEquals(0, cleanup.getSuppressed().length);
        assertExternalHandlerRestored();
    }

    @Test
    void failureLoggingCannotMaskTheMethodFailure() {
        final Invocation invocation = new Invocation();
        invocation.primary = new IllegalStateException("method failed");
        final AtomicInteger failures = new AtomicInteger();

        withLoggerFailingOn(HandlerDao.class, "Dao method invocation failed", failures,
                () -> assertSame(invocation.primary, assertThrows(IllegalStateException.class, () -> dao.inner(invocation))));

        assertEquals(1, failures.get());
        assertEquals(1, invocation.primary.getSuppressed().length);
    }

    @Test
    void daoObjectMethodsUseProxyIdentity() {
        final HandlerDao other = JdbcUtil.createDao(HandlerDao.class, dataSource,
                JdbcUtil.DaoCreationOptions.builder().targetTableName("another_entity").build());

        assertTrue(dao.equals(dao));
        assertFalse(dao.equals(other));
        assertFalse(dao.equals(null));
        assertFalse(dao.equals("unrelated"));
        assertEquals(System.identityHashCode(dao), dao.hashCode());
        assertEquals("HandlerDaoProxy@" + Integer.toHexString(System.identityHashCode(dao)), dao.toString());
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void failedAfterInvokeClosesUndeliveredStreamWithoutExecutingIt(final boolean nested) throws SQLException {
        final Connection connection = dataSource.getConnection();
        final PreparedStatement statement = mock(PreparedStatement.class);
        when(connection.prepareStatement("SELECT 1")).thenReturn(statement);
        when(statement.getConnection()).thenReturn(connection);
        clearInvocations(connection);

        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> {
            if (nested) {
                dao.callStreamRows();
            } else {
                dao.streamRows();
            }
        });

        assertEquals("rejected", failure.getMessage());
        verify(statement, never()).executeQuery();
        verify(statement).close();
        verify(connection).close();
        assertExternalHandlerRestored();
    }

    @Test
    void undeliveredQueryCloseFailureIsSuppressedOnHandlerFailure() throws SQLException {
        final Connection connection = dataSource.getConnection();
        final PreparedStatement statement = mock(PreparedStatement.class);
        when(connection.prepareStatement("SELECT 1")).thenReturn(statement);
        when(statement.getConnection()).thenReturn(connection);
        clearInvocations(connection);
        final IllegalStateException cleanup = new IllegalStateException("cleanup");

        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> dao.openQuery(() -> {
            throw cleanup;
        }));

        assertEquals("rejected", failure.getMessage());
        assertArrayEquals(new Throwable[] { cleanup }, failure.getSuppressed());
        verify(statement).close();
        verify(connection).close();
    }

    @Test
    void failedAfterInvokeLeavesPassedInStreamWithItsCaller() {
        try (Stream<Integer> source = Stream.of(1, 2)) {
            assertThrows(IllegalStateException.class, () -> dao.passThrough(source));
            assertThrows(IllegalStateException.class, () -> dao.unwrap(java.util.Optional.of(source)));
            assertEquals(List.of(1, 2), source.toList());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = { "jdk", "primitive", "seq", "wrapped" })
    void failedAfterInvokeClosesSingleUseResultsOfDefaultMethods(final String kind) {
        final AtomicInteger closed = new AtomicInteger();

        assertEquals("rejected", assertThrows(IllegalStateException.class, () -> dao.lazyResult(kind, closed::incrementAndGet)).getMessage());
        assertEquals(1, closed.get());
    }

    @Test
    void incompatibleAfterHandlerIsRejectedBeforeAWriteCanRun() {
        final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(WrongHandlerDao.class, dataSource));
        assertTrue(error.getMessage().contains("HandlerDao"), error::getMessage);
        assertTrue(error.getMessage().contains("updateRow"), error::getMessage);
    }

    @Test
    void genericHandlerTypesAreResolvedAcrossSuperclasses() {
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(WrongGenericHandlerDao.class, dataSource));
        assertEquals("ok", JdbcUtil.createDao(CompatibleDao.class, dataSource).value());
    }

    @Test
    void factoryHandlerFieldIsCheckedBeforeAnUpdateCanRun() {
        final IllegalArgumentException error = assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(WrongFactoryDao.class, dataSource));
        assertTrue(error.getMessage().contains(HandlerDao.class.getName()), error::getMessage);
        assertTrue(error.getMessage().contains("updateRow"), error::getMessage);
    }

    @Test
    void inheritedAndNestedFieldsUseTheirDeclaredTypesOnlyWhenSelected() {
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(WrongNestedDao.class, dataSource));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(WrongWildcardDao.class, dataSource));
        assertEquals("ok", JdbcUtil.createDao(ValidFactoryDao.class, dataSource).value());
    }

    @Test
    void wildcardFieldStillChecksTheHandlerImplementation() {
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.createDao(WrongImplementationDao.class, dataSource));
    }

    @Test
    void aFailureLoggingTheStartOfAnInvocationDoesNotPreventIt() {
        final AtomicInteger failures = new AtomicInteger();
        withLoggerFailingOn(HandlerDao.class, "Invoking Dao method", failures, () -> assertEquals("ok", dao.inner(new Invocation())));
        assertEquals(1, failures.get());
    }

    private String invoke(final boolean nested, final Invocation invocation) {
        return nested ? dao.outer(invocation) : dao.inner(invocation);
    }

    private void assertExternalHandlerRestored() {
        final Invocation subsequent = new Invocation();
        assertEquals("ok", dao.inner(subsequent));
        assertEquals(List.of("first.before.inner", "external.before.inner", "last.before.inner", "body.inner", "last.after.inner:ok", "external.after.inner:ok",
                "first.after.inner:ok"), subsequent.events);
    }

    public static final class Invocation {
        final List<String> events = new ArrayList<>();
        String beforeFailureHandler;
        IllegalStateException primary;
        IllegalStateException firstAfterFailure;
        IllegalStateException lastAfterFailure;
    }

    @Handler(qualifier = "FIRST", filter = { "outer", "inner" })
    @Handler(qualifier = "EXTERNAL", filter = { "outer", "inner" }, externalCallsOnly = true)
    @Handler(qualifier = "LAST", filter = { "outer", "inner" })
    public interface HandlerDao extends CrudDao<Entity, Long, HandlerDao> {
        RecordingHandler FIRST = new RecordingHandler("first");
        RecordingHandler EXTERNAL = new RecordingHandler("external");
        RecordingHandler LAST = new RecordingHandler("last");
        Jdbc.Handler<HandlerDao> REJECT_RESULT = Jdbc.HandlerFactory.createForAfterInvoke((result, proxy, args, signature) -> {
            if (result != null) {
                throw new IllegalStateException("rejected");
            }
        });

        @Handler(qualifier = "REJECT_RESULT")
        @Query("SELECT 1")
        Stream<Integer> streamRows();

        @Handler(qualifier = "REJECT_RESULT")
        default Stream<Integer> callStreamRows() {
            return streamRows();
        }

        @Handler(qualifier = "REJECT_RESULT")
        default PreparedQuery openQuery(final Runnable cleanup) throws SQLException {
            return prepareQuery("SELECT 1").onClose(cleanup);
        }

        @Handler(qualifier = "REJECT_RESULT")
        default Stream<Integer> passThrough(final Stream<Integer> source) {
            return source;
        }

        @Handler(qualifier = "REJECT_RESULT")
        default Stream<Integer> unwrap(final java.util.Optional<Stream<Integer>> source) {
            return source.orElseThrow();
        }

        @Handler(qualifier = "REJECT_RESULT")
        default Object lazyResult(final String kind, final Runnable cleanup) {
            return switch (kind) {
                case "jdk" -> java.util.stream.Stream.of(1).onClose(cleanup);
                case "primitive" -> IntStream.of(1).onClose(cleanup);
                case "wrapped" -> java.util.Optional.of(java.util.Optional.of(Stream.of(1).onClose(cleanup)));
                default -> Seq.of(List.of(1)).onClose(cleanup);
            };
        }

        default String outer(final Invocation invocation) {
            invocation.events.add("body.outer");
            return inner(invocation);
        }

        default String inner(final Invocation invocation) {
            invocation.events.add("body.inner");
            if (invocation.primary != null) {
                throw invocation.primary;
            }
            return "ok";
        }
    }

    @Test
    void defaultHandlerAcceptsAReadOnlyDao() {
        assertEquals("ok", JdbcUtil.createDao(ReadOnlyWithHandler.class, dataSource).value());
    }

    public interface ReadOnlyWithHandler extends ReadOnlyCrudDao<Entity, Long, ReadOnlyWithHandler> {
        @Handler
        default String value() {
            return "ok";
        }
    }

    public interface WrongHandlerDao extends CrudDao<Entity, Long, WrongHandlerDao> {
        @Handler(impl = AfterOnly.class)
        @Query("UPDATE entities SET id = 2 WHERE id = 1")
        int updateRow() throws SQLException;
    }

    // A mismatch here used to surface in the compiler-generated bridge only after executing the update.
    public static final class AfterOnly implements Jdbc.Handler<HandlerDao> {
        @Override
        public void afterInvoke(final Object result, final HandlerDao proxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            assertNotNull(proxy);
        }
    }

    public static class ParentHandler<P> implements Jdbc.Handler<P> {
    }

    public static final class SpecificHandler extends ParentHandler<CompatibleDao> {
    }

    public interface WrongGenericHandlerDao extends CrudDao<Entity, Long, WrongGenericHandlerDao> {
        SpecificHandler LOCAL = new SpecificHandler();

        @Handler(qualifier = "LOCAL")
        default String value() {
            return "wrong";
        }
    }

    public interface CompatibleDao extends CrudDao<Entity, Long, CompatibleDao> {
        @Handler(impl = SpecificHandler.class)
        default String value() {
            return "ok";
        }
    }

    public interface HandlerFields {
        Jdbc.Handler<HandlerDao> AFTER = Jdbc.HandlerFactory.createForAfterInvoke((result, proxy, args, signature) -> assertNotNull(proxy));
        Jdbc.Handler<? extends HandlerDao> NARROW = AFTER;
        Jdbc.Handler<?> UNKNOWN = new AfterOnly();
        Jdbc.Handler<? super HandlerDao> BROAD = Jdbc.HandlerFactory.<Object> createForBeforeInvoke((proxy, args, signature) -> assertNotNull(proxy));

        class Nested<P> {
            static final Nested<HandlerDao>.Typed TYPED = new Nested<HandlerDao>().new Typed();

            class Typed extends ParentHandler<P> {
            }
        }
    }

    public interface WrongFactoryDao extends CrudDao<Entity, Long, WrongFactoryDao>, HandlerFields {
        @Handler(qualifier = "AFTER")
        @Query("UPDATE entities SET id = 2 WHERE id = 1")
        int updateRow() throws SQLException;
    }

    @Handler(qualifier = "TYPED", filter = "value")
    public interface WrongNestedDao extends CrudDao<Entity, Long, WrongNestedDao>, HandlerFields {
        default String value() {
            return "wrong";
        }
    }

    public interface WrongWildcardDao extends CrudDao<Entity, Long, WrongWildcardDao>, HandlerFields {
        @Handler(qualifier = "NARROW")
        default String value() {
            return "wrong";
        }
    }

    public interface WrongImplementationDao extends CrudDao<Entity, Long, WrongImplementationDao>, HandlerFields {
        @Handler(qualifier = "UNKNOWN")
        default String value() {
            return "wrong";
        }
    }

    public interface ValidFactoryDao extends ReadOnlyCrudDao<Entity, Long, ValidFactoryDao>, HandlerFields {
        @Handler(qualifier = "BROAD")
        default String value() {
            return "ok";
        }
    }

    public static final class RecordingHandler implements Jdbc.Handler<HandlerDao> {
        private final String name;

        RecordingHandler(final String name) {
            this.name = name;
        }

        @Override
        public void beforeInvoke(final HandlerDao proxy, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            final Invocation invocation = (Invocation) args[0];
            final String method = signature._1.getName();
            invocation.events.add(name + ".before." + method);
            if (method.equals("inner") && name.equals(invocation.beforeFailureHandler)) {
                throw invocation.primary;
            }
        }

        @Override
        public void afterInvoke(final Object result, final HandlerDao proxy, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            final Invocation invocation = (Invocation) args[0];
            final String method = signature._1.getName();
            invocation.events.add(name + ".after." + method + ":" + result);
            if (method.equals("inner")) {
                final IllegalStateException failure = name.equals("first") ? invocation.firstAfterFailure
                        : name.equals("last") ? invocation.lastAfterFailure : null;
                if (failure != null) {
                    throw failure;
                }
            }
        }
    }

    @lombok.Data
    public static class Entity {
        @Id
        private Long id;
    }

    // ---- Handler result handle scanning ----

    @Table(name = "scan_item")
    public static final class ScanItem {
        @Id
        public long id;
        public String name;
    }

    /**
     * A row that counts how often its cells are iterated. Its first cell is the driver handle the current test
     * supplies, so that a failing handler has something to release.
     */
    public static final class CountingRow extends ArrayList<Object> {
        private static final long serialVersionUID = 1L;
        static final AtomicInteger SCANS = new AtomicInteger();
        static volatile Blob handle;

        public CountingRow() {
            super.add(handle);
        }

        public CountingRow(final int initialCapacity) {
            super(initialCapacity + 1);
            super.add(handle);
        }

        @Override
        public Iterator<Object> iterator() {
            SCANS.incrementAndGet();
            return super.iterator();
        }
    }

    public interface PlainScanDao extends CrudDao<ScanItem, Long, PlainScanDao> {
        @Query("SELECT id FROM scan_item ORDER BY id")
        List<CountingRow> listRows() throws SQLException;
    }

    @Handler(qualifier = "BEFORE_ONLY", filter = "listRows")
    public interface BeforeOnlyScanDao extends CrudDao<ScanItem, Long, BeforeOnlyScanDao> {
        Jdbc.Handler<BeforeOnlyScanDao> BEFORE_ONLY = Jdbc.HandlerFactory.createForBeforeInvoke((proxy, args, signature) -> {
            // Inspects the arguments only.
        });

        @Query("SELECT id FROM scan_item ORDER BY id")
        List<CountingRow> listRows() throws SQLException;
    }

    @Handler(qualifier = "REJECTING", filter = "listRows")
    public interface RejectingScanDao extends CrudDao<ScanItem, Long, RejectingScanDao> {
        Jdbc.Handler<RejectingScanDao> REJECTING = Jdbc.HandlerFactory.createForAfterInvoke((result, proxy, args, signature) -> {
            throw new IllegalStateException("rejected");
        });

        @Query("SELECT id FROM scan_item ORDER BY id")
        List<CountingRow> listRows() throws SQLException;
    }

    // The external-only handler acts after the call, but never for a call nested in another DAO method.
    @Handler(qualifier = "AFTER_EXTERNAL", filter = "listRows", externalCallsOnly = true)
    @Handler(qualifier = "BEFORE_ONLY", filter = { "outer", "listRows" })
    public interface MixedScanDao extends CrudDao<ScanItem, Long, MixedScanDao> {
        AtomicInteger AFTER_CALLS = new AtomicInteger();

        Jdbc.Handler<MixedScanDao> AFTER_EXTERNAL = Jdbc.HandlerFactory.createForAfterInvoke((result, proxy, args, signature) -> AFTER_CALLS.incrementAndGet());

        Jdbc.Handler<MixedScanDao> BEFORE_ONLY = Jdbc.HandlerFactory.createForBeforeInvoke((proxy, args, signature) -> {
            // Inspects the arguments only.
        });

        @Query("SELECT id FROM scan_item ORDER BY id")
        List<CountingRow> listRows() throws SQLException;

        default List<CountingRow> outer() throws SQLException {
            return listRows();
        }
    }

    @Nested
    @Tag("integration")
    class ResultHandleScanTests {
        private JdbcDataSource h2DataSource;
        private Connection keeper;

        @BeforeEach
        void createTableAndResetRows() throws SQLException {
            h2DataSource = new JdbcDataSource();
            h2DataSource.setURL("jdbc:h2:mem:handler_result_scan_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
            keeper = h2DataSource.getConnection();
            try (Statement statement = keeper.createStatement()) {
                statement.execute("CREATE TABLE scan_item (id BIGINT PRIMARY KEY, name VARCHAR(40))");
                statement.execute("INSERT INTO scan_item (id, name) VALUES (1, 'a'), (2, 'b')");
            }
            CountingRow.SCANS.set(0);
            CountingRow.handle = mock(Blob.class);
        }

        @AfterEach
        void dropDatabase() throws SQLException {
            try (Statement statement = keeper.createStatement()) {
                statement.execute("DROP ALL OBJECTS");
            } finally {
                keeper.close();
            }
        }

        private int unhandledScans() throws SQLException {
            final int before = CountingRow.SCANS.get();
            assertEquals(2, JdbcUtil.createDao(PlainScanDao.class, h2DataSource).listRows().size());
            return CountingRow.SCANS.getAndSet(before) - before;
        }

        private int scansOf(final Throwables.Runnable<SQLException> call) throws SQLException {
            final int before = CountingRow.SCANS.get();
            call.run();
            return CountingRow.SCANS.get() - before;
        }

        @Test
        void aHandlerActingBeforeTheCallOnlyDoesNotScanTheRows() throws SQLException {
            final BeforeOnlyScanDao scanDao = JdbcUtil.createDao(BeforeOnlyScanDao.class, h2DataSource);
            assertEquals(unhandledScans(), scansOf(() -> assertEquals(2, scanDao.listRows().size())));
            verify(CountingRow.handle, never()).free();
        }

        @Test
        void aFailingAfterInvokeStillReleasesTheHandlesOfTheRows() throws SQLException {
            final RejectingScanDao scanDao = JdbcUtil.createDao(RejectingScanDao.class, h2DataSource);
            final int unhandled = unhandledScans();
            final int scans = scansOf(() -> assertEquals("rejected", assertThrows(IllegalStateException.class, scanDao::listRows).getMessage()));

            assertTrue(scans >= unhandled + 2, "Each row is scanned for handles before afterInvoke can replace its cells");
            verify(CountingRow.handle, atLeastOnce()).free();
        }

        @Test
        void anExternalOnlyAfterInvokeScansExternalCallsOnly() throws SQLException {
            final MixedScanDao scanDao = JdbcUtil.createDao(MixedScanDao.class, h2DataSource);
            final int unhandled = unhandledScans();
            MixedScanDao.AFTER_CALLS.set(0);

            assertTrue(scansOf(() -> assertEquals(2, scanDao.listRows().size())) >= unhandled + 2);
            assertEquals(1, MixedScanDao.AFTER_CALLS.get());

            assertEquals(unhandled, scansOf(() -> assertEquals(2, scanDao.outer().size())), "A nested call scans no row that no afterInvoke can reject");
            assertEquals(1, MixedScanDao.AFTER_CALLS.get(), "The external-only handler does not run for the nested call");
            verify(CountingRow.handle, never()).free();
        }
    }

    // ---- Callback arguments replaced by a handler ----

    public static final class ReplaceCallbacks implements Jdbc.Handler<DaoBase<?, ?>> {
        @Override
        public void beforeInvoke(final DaoBase<?, ?> proxy, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature) {
            for (int i = 0; i < args.length; i++) {
                if (!(args[i] instanceof Condition || args[i] instanceof Collection)) {
                    args[i] = "no callback";
                }
            }
        }
    }

    @Handler(impl = ReplaceCallbacks.class, filter = { "list", "findFirst", "findOnlyOne", "query" })
    public interface ReplacedCallbackDao extends CrudDao<ScanItem, Long, ReplacedCallbackDao> {
    }

    // Nothing closes a query that is prepared before the wrong callback is noticed.
    @ParameterizedTest
    @ValueSource(strings = { "list", "listBi", "listFilter", "listBiFilter", "listColumns", "findFirst", "findFirstBi", "findOnlyOne", "findOnlyOneBi",
            "findFirstColumns", "query", "queryBi", "queryColumns" })
    void aCallbackOfTheWrongTypeIsRejectedBeforeTheQueryIsPrepared(final String read) throws SQLException {
        final ReplacedCallbackDao replaced = JdbcUtil.createDao(ReplacedCallbackDao.class, dataSource);
        final Connection connection = dataSource.getConnection();
        final PreparedStatement statement = mock(PreparedStatement.class);
        when(connection.prepareStatement(anyString())).thenReturn(statement);
        final Condition cond = Filters.eq("id", 1L);
        final List<String> names = List.of("id");
        final Jdbc.RowMapper<Long> mapper = rs -> rs.getLong(1);
        final Jdbc.BiRowMapper<Long> biMapper = (rs, labels) -> rs.getLong(1);
        final Jdbc.ResultExtractor<Long> extractor = rs -> 1L;
        final Jdbc.BiResultExtractor<Long> biExtractor = (rs, labels) -> 1L;

        assertThrows(ClassCastException.class, () -> {
            switch (read) {
                case "list" -> replaced.list(cond, mapper);
                case "listBi" -> replaced.list(cond, biMapper);
                case "listFilter" -> replaced.list(cond, rs -> true, mapper);
                case "listBiFilter" -> replaced.list(cond, (rs, labels) -> true, biMapper);
                case "listColumns" -> replaced.list(names, cond, mapper);
                case "findFirst" -> replaced.findFirst(cond, mapper);
                case "findFirstBi" -> replaced.findFirst(cond, biMapper);
                case "findOnlyOne" -> replaced.findOnlyOne(cond, mapper);
                case "findOnlyOneBi" -> replaced.findOnlyOne(cond, biMapper);
                case "findFirstColumns" -> replaced.findFirst(names, cond, mapper);
                case "query" -> replaced.query(cond, extractor);
                case "queryBi" -> replaced.query(cond, biExtractor);
                case "queryColumns" -> replaced.query(names, cond, extractor);
                default -> throw new AssertionError(read);
            }
        });
        verify(connection, never()).prepareStatement(anyString());
    }

    // ---- Local handler resolution vs Spring prototype ----

    public interface LocalHandlerDao extends NonUpdateCrudDao<DaoImplIntegrationTest.UserAccount, Long, LocalHandlerDao> {
        LocalHandler DAO_LOCAL_LIFECYCLE_HANDLER = new LocalHandler();

        @Handler(qualifier = "DAO_LOCAL_LIFECYCLE_HANDLER")
        default String getMessage() {
            return "ok";
        }
    }

    public static final class LocalHandler implements Jdbc.Handler<LocalHandlerDao> {
        final AtomicInteger invocations = new AtomicInteger();

        @Override
        public void beforeInvoke(final LocalHandlerDao proxy, final Object[] args, final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            invocations.incrementAndGet();
        }
    }

    public static final class PrototypeHandler implements Jdbc.Handler<Object> {
    }

    @Nested
    @Tag("integration")
    class LocalHandlerResolutionTests {
        @AfterEach
        void clearContext() {
            new SpringApplicationContext().setApplicationContext(null);
        }

        @Test
        void daoLocalHandlerDoesNotCreateAnUnusedSpringPrototype() {
            final AtomicInteger created = new AtomicInteger();
            LocalHandlerDao.DAO_LOCAL_LIFECYCLE_HANDLER.invocations.set(0);
            try (AnnotationConfigApplicationContext context = new AnnotationConfigApplicationContext();
                 com.zaxxer.hikari.HikariDataSource ds = (com.zaxxer.hikari.HikariDataSource) JdbcUtil
                         .createHikariDataSource("jdbc:h2:mem:local_handler_review", "sa", "")) {
                context.registerBean(SpringApplicationContext.class);
                context.registerBean("DAO_LOCAL_LIFECYCLE_HANDLER", PrototypeHandler.class, () -> {
                    created.incrementAndGet();
                    return new PrototypeHandler();
                }, definition -> definition.setScope(ConfigurableBeanFactory.SCOPE_PROTOTYPE));
                context.refresh();

                final LocalHandlerDao localDao = JdbcUtil.createDao(LocalHandlerDao.class, ds);
                assertEquals("ok", localDao.getMessage());
                assertEquals(1, LocalHandlerDao.DAO_LOCAL_LIFECYCLE_HANDLER.invocations.get());
                assertEquals(0, created.get());
            }
        }
    }

    // ---- External-only handler forwarded selection snapshot ----

    @Table("handler_snapshot_item")
    public static class SnapshotItem {
        @Id
        private Long id;
        private String name;
        private String label;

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

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }
    }

    public static class NoopSnapshotHandler implements Jdbc.Handler<Object> {
    }

    @Handler(impl = NoopSnapshotHandler.class, filter = { "batchGet" })
    public interface ExternalListHandlerDao extends CrudDao<SnapshotItem, Long, ExternalListHandlerDao> {
        @Handler(impl = NoopSnapshotHandler.class, externalCallsOnly = true)
        @Override
        List<SnapshotItem> list(Collection<String> selectPropNames, Condition cond) throws SQLException;
    }

    @Test
    @Tag("integration")
    void nestedExternalOnlyHandlerStillSnapshotsForwardedSelection() throws SQLException {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:handler_snapshot_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE handler_snapshot_item (id BIGINT PRIMARY KEY, name VARCHAR(64), label VARCHAR(64))");
            stmt.execute("INSERT INTO handler_snapshot_item (id, name, label) VALUES (1, 'a', 'x'), (2, 'b', 'y')");
        }

        final ExternalListHandlerDao snapshotDao = JdbcUtil.createDao(ExternalListHandlerDao.class, ds);
        final Collection<String> lyingSelection = new AbstractCollection<>() {
            private final List<String> backing = List.of("name");

            @Override
            public Iterator<String> iterator() {
                return backing.iterator();
            }

            @Override
            public int size() {
                return backing.size();
            }

            @Override
            public boolean contains(final Object o) {
                return "id".equals(o) || backing.contains(o);
            }
        };

        final List<SnapshotItem> rows = snapshotDao.batchGet(List.of(1L, 2L), lyingSelection, 1);
        assertEquals(2, rows.size());
        assertEquals(Set.of("a", "b"), Set.of(rows.get(0).getName(), rows.get(1).getName()));
    }

    // ---- Handler proxy type, afterInvoke overload, perf logging, pending resources, BoundInputs & CapturedHandles ----

    public static class ProxyTypedHandler implements Jdbc.Handler<java.lang.reflect.Proxy> {
        final AtomicInteger beforeCount = new AtomicInteger();

        @Override
        public void beforeInvoke(final java.lang.reflect.Proxy targetDao, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            beforeCount.incrementAndGet();
        }
    }

    public static class OverloadedAfterInvokeHandler implements Jdbc.Handler<Object> {
        @SuppressWarnings("unused")
        public void afterInvoke(final Object singleArg) {
        }
    }

    public static class FailingAfterInvokeHandler implements Jdbc.Handler<Object> {
        @Override
        public void afterInvoke(final Object result, final Object targetDao, final Object[] args,
                final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> methodSignature) {
            throw new IllegalStateException("after-invoke-boom");
        }
    }

    public static class CustomCloseable implements AutoCloseable {
        boolean closed;

        @Override
        public void close() {
            closed = true;
        }
    }

    @Handler(impl = ProxyTypedHandler.class, filter = { "proxyCall", "list" })
    @Handler(impl = OverloadedAfterInvokeHandler.class, filter = { "overloadedCall" })
    @Handler(impl = FailingAfterInvokeHandler.class, filter = { "failAfter" })
    @com.landawn.abacus.jdbc.annotation.PerfLog(daoMethodPerfLogThresholdMillis = 0, filter = { "perf" })
    public interface HandlerEdgeDao extends CrudDao<SnapshotItem, Long, HandlerEdgeDao> {
        default String proxyCall() {
            return "proxy-ok";
        }

        default String overloadedCall() {
            return "overload-ok";
        }

        default List<String> list(final Collection<String> cols, final String tag) {
            return List.of(tag);
        }

        default String perfOk() {
            return "perf-ok";
        }

        default String perfFail() {
            throw new IllegalStateException("perf-body-fail");
        }

        default AutoCloseable failAfterCustomCloseable(final CustomCloseable c) {
            return c;
        }

        @Query(value = "{call sp_out(?)}", procedure = true)
        @com.landawn.abacus.jdbc.annotation.OutParameter(position = 1, sqlType = java.sql.Types.INTEGER)
        Jdbc.OutParamResult failAfterOutParamOnly() throws SQLException;

        @Query("SELECT id, name FROM handler_snapshot_item")
        com.landawn.abacus.util.Dataset failAfterDataset() throws SQLException;

        @Query("SELECT '{\"SnapshotItem\":{\"id\":1}}' FROM handler_snapshot_item")
        com.landawn.abacus.util.EntityId failAfterEntityId() throws SQLException;

        @Query("SELECT id, name FROM handler_snapshot_item")
        Object[] failAfterObjectArray() throws SQLException;

        @Query("SELECT id, name FROM handler_snapshot_item")
        java.util.Map<String, Object> failAfterMap() throws SQLException;

        @Query("SELECT id, name FROM handler_snapshot_item")
        List<java.util.Map<String, Object>> failAfterListOfMaps() throws SQLException;
    }

    @Test
    void handlerProxyTypeOverloadBatchListAndPerfLogDiagnostics() throws Throwable {
        final HandlerEdgeDao edgeDao = JdbcUtil.createDao(HandlerEdgeDao.class, dataSource);
        assertEquals("proxy-ok", edgeDao.proxyCall());
        assertEquals("overload-ok", edgeDao.overloadedCall());
        assertEquals(List.of("t"), edgeDao.list(List.of("name"), "t"));

        // PerfLog disabled branch (L7064)
        final boolean prevPerfAllowed = JdbcUtil.isDaoMethodPerfLogAllowed;
        try {
            JdbcUtil.isDaoMethodPerfLogAllowed = false;
            assertEquals("perf-ok", edgeDao.perfOk());
            JdbcUtil.isDaoMethodPerfLogAllowed = true;
            assertEquals("perf-ok", edgeDao.perfOk());

            // PerfLog diagnostic failures: Exception & LinkageError dropped on success, Error propagates, failure != null attaches suppressed (L7072)
            final AtomicInteger logFailures = new AtomicInteger();
            withLoggerFailingOn(HandlerEdgeDao.class, "[DAO-QUERY-OPERATION-PERF]", logFailures, () -> {
                assertEquals("perf-ok", edgeDao.perfOk());
            });
            assertTrue(logFailures.get() >= 1);

            final Method logPerf = DaoImpl.class.getDeclaredMethod("logDaoMethodPerf", com.landawn.abacus.logging.Logger.class, String.class, long.class,
                    long.class, Throwable.class);
            logPerf.setAccessible(true);
            final com.landawn.abacus.logging.Logger mockLogger = mock(com.landawn.abacus.logging.Logger.class);
            when(mockLogger.isInfoEnabled()).thenReturn(true);
            org.mockito.Mockito.doThrow(new LinkageError("log-link"))
                    .when(mockLogger)
                    .info(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
            assertEquals(null, logPerf.invoke(null, mockLogger, "m", 0L, System.nanoTime() - 1_000_000L, null));

            org.mockito.Mockito.doThrow(new AssertionError("log-err"))
                    .when(mockLogger)
                    .info(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
            final Throwable errResult = (Throwable) logPerf.invoke(null, mockLogger, "m", 0L, System.nanoTime() - 1_000_000L, null);
            assertTrue(errResult instanceof AssertionError);

            final IllegalStateException primary = new IllegalStateException("perf-body-fail");
            org.mockito.Mockito.doThrow(new RuntimeException("log-after-fail"))
                    .when(mockLogger)
                    .info(org.mockito.ArgumentMatchers.anyString(), org.mockito.ArgumentMatchers.any(), org.mockito.ArgumentMatchers.any());
            final Throwable combined = (Throwable) logPerf.invoke(null, mockLogger, "m", 0L, System.nanoTime() - 1_000_000L, primary);
            assertSame(primary, combined);
            assertTrue(primary.getSuppressed().length >= 1);
        } finally {
            JdbcUtil.isDaoMethodPerfLogAllowed = prevPerfAllowed;
        }
    }

    @Test
    @Tag("integration")
    void pendingResourcesAndCapturedHandlesRecoveryOnHandlerFailure() throws Exception {
        final JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:handler_pending_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        try (Connection conn = h2.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE handler_snapshot_item (id BIGINT PRIMARY KEY, name VARCHAR(64))");
            st.execute("INSERT INTO handler_snapshot_item (id, name) VALUES (1, 'a')");
        }

        final HandlerEdgeDao edgeDao = JdbcUtil.createDao(HandlerEdgeDao.class, h2);
        // Non-single-use AutoCloseable is NOT closed by pendingResource (L7335)
        final CustomCloseable cc = new CustomCloseable();
        assertThrows(IllegalStateException.class, () -> edgeDao.failAfterCustomCloseable(cc));
        assertFalse(cc.closed);

        // Dataset / EntityId / Object[] / Map / List<Map> shapes (L7327)
        assertThrows(IllegalStateException.class, edgeDao::failAfterDataset);
        assertThrows(IllegalStateException.class, edgeDao::failAfterEntityId);
        assertThrows(IllegalStateException.class, edgeDao::failAfterObjectArray);
        assertThrows(IllegalStateException.class, edgeDao::failAfterMap);
        assertThrows(IllegalStateException.class, edgeDao::failAfterListOfMaps);

        // Procedure returning OutParamResult directly (L7478 value == outputs)
        final DataSource procDs = mock(DataSource.class);
        final Connection procConn = mock(Connection.class);
        final java.sql.CallableStatement procCs = mock(java.sql.CallableStatement.class);
        when(procDs.getConnection()).thenReturn(procConn);
        when(procConn.prepareCall(org.mockito.ArgumentMatchers.anyString())).thenReturn(procCs);
        when(procCs.getConnection()).thenReturn(procConn);
        when(procCs.getUpdateCount()).thenReturn(-1);
        when(procCs.getInt(1)).thenReturn(7);
        final HandlerEdgeDao procDao = JdbcUtil.createDao(HandlerEdgeDao.class, procDs);
        assertThrows(IllegalStateException.class, procDao::failAfterOutParamOnly);

        // CapturedHandles.recover fallback to visitContents (L7491-7492)
        final Class<?> capturedClass = Class.forName("com.landawn.abacus.jdbc.DaoImpl$CapturedHandles");
        final var ctor = capturedClass.getDeclaredConstructor(Object[].class);
        ctor.setAccessible(true);
        final Object handles = ctor.newInstance(new Object[] { new Object[0] });
        final Class<?> shapeClass = Jdbc.ResultShape.class;
        final Object cellsShape = Jdbc.ResultShape.CELLS;
        final Method capture = capturedClass.getDeclaredMethod("capture", Object.class, shapeClass);
        capture.setAccessible(true);

        final Blob blob = mock(Blob.class);
        final AtomicInteger calls = new AtomicInteger();
        final Collection<Object> flakyColl = new AbstractCollection<>() {
            @Override
            public Iterator<Object> iterator() {
                if (calls.getAndIncrement() == 0) {
                    throw new IllegalStateException("first-scan-fails");
                }
                return List.<Object> of(blob).iterator();
            }

            @Override
            public int size() {
                return 1;
            }
        };
        final var thrown = assertThrows(java.lang.reflect.InvocationTargetException.class, () -> capture.invoke(handles, flakyColl, cellsShape));
        assertEquals("first-scan-fails", thrown.getCause().getMessage());
        final Method release = capturedClass.getDeclaredMethod("release", Throwable.class);
        release.setAccessible(true);
        release.invoke(handles, new IllegalStateException("release"));
        verify(blob, atLeastOnce()).free();
    }

    @Test
    void boundInputs_coversIsForForwardMarkStreamSourceAndObserve() {
        final Object[] args = new Object[] { "a" };
        final Object[] forwarded = new Object[] { "b" };
        final Object[] unrelated = new Object[] { "c" };
        final Blob blob = mock(Blob.class);
        final AbstractQuery<?, ?> sourceQuery = mock(AbstractQuery.class);

        final Object prev = DaoImpl.BoundInputs.enter(null);
        try {
            // CURRENT is null: observe is a no-op (L7421), isFor(null) false (L7368), markStreamSource no-op (L7386)
            assertFalse(DaoImpl.BoundInputs.isFor(null));
            assertFalse(DaoImpl.BoundInputs.isFor(args));
            DaoImpl.BoundInputs.observe(blob);
            DaoImpl.BoundInputs.markStreamSource(null, sourceQuery);
            DaoImpl.BoundInputs.markStreamSource(args, sourceQuery);

            // CURRENT is args array
            DaoImpl.BoundInputs.enter(args);
            assertTrue(DaoImpl.BoundInputs.isFor(args));
            assertFalse(DaoImpl.BoundInputs.isFor(unrelated));
            DaoImpl.BoundInputs.forward(args, forwarded);
            assertTrue(DaoImpl.BoundInputs.isFor(args));
            assertTrue(DaoImpl.BoundInputs.isFor(forwarded));
            assertFalse(DaoImpl.BoundInputs.isFor(unrelated));

            DaoImpl.BoundInputs.observe(blob);
            assertTrue(DaoImpl.BoundInputs.isCurrentInput(blob));

            // markStreamSource with args, forwarded, and unrelated (L7386)
            DaoImpl.BoundInputs.markStreamSource(unrelated, sourceQuery);
            assertEquals(null, DaoImpl.BoundInputs.forStream(sourceQuery));
            DaoImpl.BoundInputs.markStreamSource(forwarded, sourceQuery);
            assertNotNull(DaoImpl.BoundInputs.forStream(sourceQuery));
            DaoImpl.BoundInputs.markStreamSource(args, sourceQuery);
            assertNotNull(DaoImpl.BoundInputs.forStream(sourceQuery));
        } finally {
            DaoImpl.BoundInputs.restore(prev);
        }
    }
}
