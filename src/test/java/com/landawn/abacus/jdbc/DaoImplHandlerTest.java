package com.landawn.abacus.jdbc;

import static com.landawn.abacus.jdbc.FailingLogAppender.withLoggerFailingOn;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.Method;
import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.jdbc.annotation.Handler;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.ReadOnlyCrudDao;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.Seq;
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
}
