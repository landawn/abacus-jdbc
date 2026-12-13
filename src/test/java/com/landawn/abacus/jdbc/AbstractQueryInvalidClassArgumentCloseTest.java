package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import javax.sql.DataSource;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.Dataset;

/**
 * AbstractQuery: {@code query(Class)}, {@code queryThenApply(Class, func)}, {@code queryThenAccept(Class, consumer)} and {@code foreach(Class, consumer)}
 * close the query when the class is not a bean class or has invalid property metadata (before the statement runs), and
 * {@code setParameters}/{@code setParametersFrom(Collection, Class)}
 * close it when the element type can't be resolved, as every other invalid argument of these methods does.
 */
class AbstractQueryInvalidClassArgumentCloseTest extends AbstractQueryTestSupport {

    public static class DatasetRow {
        private int id;
        private String name;

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public static final class UnresolvableParameterValue {
    }

    private static void runEntityMethod(final AbstractQuery<?, ?> q, final int method, final Class<?> cls) throws SQLException {
        switch (method) {
            case 0 -> q.query(cls);
            case 1 -> q.queryThenApply(cls, dataset -> dataset);
            case 2 -> q.queryThenAccept(cls, dataset -> {
            });
            default -> q.foreach(cls, row -> {
            });
        }
    }

    // A class that is not a bean class used to leave the query (statement, close handlers) open: the check ran outside any
    // cleanup. It is closed now, also when the query is kept open for reuse, as for a null class.
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void nonBeanClassClosesTheQueryBeforeItRuns(final boolean closeAfterExecution) throws SQLException {
        for (int method = 0; method < 4; method++) {
            final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
            final AtomicInteger handlerRuns = new AtomicInteger();
            final TestQuery q = new TestQuery(stmt).closeAfterExecution(closeAfterExecution).onClose(handlerRuns::incrementAndGet);
            final int m = method;

            final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> runEntityMethod(q, m, String.class), "method " + method);

            assertTrue(thrown.getMessage().contains("not a valid entity class"), thrown.getMessage());
            assertTrue(q.isClosed, "method " + method);
            assertEquals(1, handlerRuns.get(), "method " + method);
            verify(stmt).close();
            verify(stmt, never()).executeQuery();
            verify(stmt, never()).execute();
        }
    }

    // BUG FIX: the class was only checked to be a bean class; its property metadata was resolved by the row extractor once the
    // statement had run, so a bean class with invalid metadata failed after the statement (and a procedure's writes), leaving a
    // reusable query open. It is rejected before the statement runs now, and the query is closed, as list(Class) does.
    @ParameterizedTest
    @ValueSource(booleans = { true, false })
    void beanClassWithInvalidPropertyMetadataClosesTheQueryBeforeItRuns(final boolean closeAfterExecution) throws SQLException {
        for (int method = 0; method < 4; method++) {
            final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
            final AtomicInteger handlerRuns = new AtomicInteger();
            final TestQuery q = new TestQuery(stmt).closeAfterExecution(closeAfterExecution).onClose(handlerRuns::incrementAndGet);
            final int m = method;

            final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class,
                    () -> runEntityMethod(q, m, AbstractQueryStreamTest.BlankPaddedColumnBean.class), "method " + method);

            assertTrue(thrown.getMessage().contains("whitespace"), thrown.getMessage());
            assertTrue(q.isClosed, "method " + method);
            assertEquals(1, handlerRuns.get(), "method " + method);
            verify(stmt).close();
            verify(stmt, never()).executeQuery();
            verify(stmt, never()).execute();
        }
    }

    // Null arguments are checked before resolving bean metadata (matching listThenApply/listThenAccept):
    // closed query (ISE), null class, null callback, then non-bean class / invalid metadata.
    @Test
    void nullCallbackIsReportedBeforeInvalidPropertyMetadata() throws SQLException {
        final TestQuery nullFunction = new TestQuery(Mockito.mock(PreparedStatement.class));
        final IllegalArgumentException functionFailure = assertThrows(IllegalArgumentException.class,
                () -> nullFunction.queryThenApply(AbstractQueryStreamTest.BlankPaddedColumnBean.class,
                        (com.landawn.abacus.util.Throwables.Function<Dataset, Object, RuntimeException>) null));
        assertTrue(functionFailure.getMessage().contains("func"), functionFailure.getMessage());
        assertTrue(nullFunction.isClosed);

        final TestQuery nullConsumer = new TestQuery(Mockito.mock(PreparedStatement.class));
        final IllegalArgumentException consumerFailure = assertThrows(IllegalArgumentException.class,
                () -> nullConsumer.queryThenAccept(AbstractQueryStreamTest.BlankPaddedColumnBean.class,
                        (com.landawn.abacus.util.Throwables.Consumer<Dataset, RuntimeException>) null));
        assertTrue(consumerFailure.getMessage().contains("consumer"), consumerFailure.getMessage());
        assertTrue(nullConsumer.isClosed);

        final TestQuery nullForeachConsumer = new TestQuery(Mockito.mock(PreparedStatement.class));
        final IllegalArgumentException foreachFailure = assertThrows(IllegalArgumentException.class,
                () -> nullForeachConsumer.foreach(AbstractQueryStreamTest.BlankPaddedColumnBean.class, null));
        assertTrue(foreachFailure.getMessage().contains("rowConsumer"), foreachFailure.getMessage());
        assertTrue(nullForeachConsumer.isClosed);

        for (int method = 0; method < 4; method++) {
            final TestQuery closed = new TestQuery(Mockito.mock(PreparedStatement.class));
            closed.close();
            final int m = method;
            assertThrows(IllegalStateException.class, () -> runEntityMethod(closed, m, AbstractQueryStreamTest.BlankPaddedColumnBean.class),
                    "method " + method);
        }
    }

    // The failure of the class check stays primary; a failure of the close is attached to it.
    @Test
    void closeFailureIsSuppressedOnTheNonBeanClassFailure() throws SQLException {
        for (int method = 0; method < 4; method++) {
            final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
            final LinkageError closeFailure = new LinkageError("close failed " + method);
            doThrow(closeFailure).when(stmt).close();
            final TestQuery q = new TestQuery(stmt);
            final int m = method;

            final IllegalArgumentException thrown = assertThrows(IllegalArgumentException.class, () -> runEntityMethod(q, m, String.class), "method " + method);

            assertTrue(q.isClosed, "method " + method);
            assertTrue(Arrays.asList(thrown.getSuppressed()).contains(closeFailure), "method " + method);
        }
    }

    // Validation order: closed query (ISE), null class, null callback, then non-bean class / invalid metadata.
    @Test
    void validationOrderIsClosedThenNullArgumentsThenClassMetadata() throws SQLException {
        final TestQuery nullClass = new TestQuery(Mockito.mock(PreparedStatement.class));
        final IllegalArgumentException nullClassFailure = assertThrows(IllegalArgumentException.class,
                () -> nullClass.queryThenApply((Class<?>) null, dataset -> dataset));
        assertTrue(nullClassFailure.getMessage().contains("entityClassForExtractor"), nullClassFailure.getMessage());
        assertTrue(nullClass.isClosed);

        final TestQuery nonBeanAndNullFunction = new TestQuery(Mockito.mock(PreparedStatement.class));
        final IllegalArgumentException nullFunctionFailure = assertThrows(IllegalArgumentException.class, () -> nonBeanAndNullFunction
                .queryThenApply(String.class, (com.landawn.abacus.util.Throwables.Function<Dataset, Object, RuntimeException>) null));
        assertTrue(nullFunctionFailure.getMessage().contains("func"), nullFunctionFailure.getMessage());
        assertTrue(nonBeanAndNullFunction.isClosed);

        final TestQuery nonBeanAndNullConsumer = new TestQuery(Mockito.mock(PreparedStatement.class));
        final IllegalArgumentException nullConsumerFailure = assertThrows(IllegalArgumentException.class,
                () -> nonBeanAndNullConsumer.queryThenAccept(String.class, (com.landawn.abacus.util.Throwables.Consumer<Dataset, RuntimeException>) null));
        assertTrue(nullConsumerFailure.getMessage().contains("consumer"), nullConsumerFailure.getMessage());
        assertTrue(nonBeanAndNullConsumer.isClosed);

        final TestQuery nonBeanWithFunction = new TestQuery(Mockito.mock(PreparedStatement.class));
        final IllegalArgumentException classFailure = assertThrows(IllegalArgumentException.class,
                () -> nonBeanWithFunction.queryThenApply(String.class, dataset -> dataset));
        assertTrue(classFailure.getMessage().contains("not a valid entity class"), classFailure.getMessage());
        assertTrue(nonBeanWithFunction.isClosed);

        final TestQuery beanAndNullFunction = new TestQuery(Mockito.mock(PreparedStatement.class));
        final IllegalArgumentException functionFailure = assertThrows(IllegalArgumentException.class, () -> beanAndNullFunction.queryThenApply(DatasetRow.class,
                (com.landawn.abacus.util.Throwables.Function<Dataset, Object, RuntimeException>) null));
        assertTrue(functionFailure.getMessage().contains("func"), functionFailure.getMessage());
        assertTrue(beanAndNullFunction.isClosed);

        for (int method = 0; method < 4; method++) {
            final TestQuery closed = new TestQuery(Mockito.mock(PreparedStatement.class));
            closed.close();
            final int m = method;
            assertThrows(IllegalStateException.class, () -> runEntityMethod(closed, m, String.class), "method " + method);
        }
    }

    // A bean class still runs the query and types the Dataset; a reusable query stays open.
    @Test
    void beanClassStillRunsTheQuery() throws SQLException {
        for (int method = 0; method < 3; method++) {
            final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
            final ResultSet rs = Mockito.mock(ResultSet.class);
            final ResultSetMetaData metaData = Mockito.mock(ResultSetMetaData.class);
            when(metaData.getColumnCount()).thenReturn(2);
            when(metaData.getColumnLabel(1)).thenReturn("id");
            when(metaData.getColumnLabel(2)).thenReturn("name");
            when(rs.getMetaData()).thenReturn(metaData);
            when(rs.next()).thenReturn(true, false);
            when(rs.getInt(1)).thenReturn(7);
            when(rs.getString(2)).thenReturn("seven");
            when(stmt.executeQuery()).thenReturn(rs);
            final TestQuery q = new TestQuery(stmt).closeAfterExecution(false);
            final List<Dataset> datasets = new ArrayList<>();

            switch (method) {
                case 0 -> datasets.add(q.query(DatasetRow.class));
                case 1 -> datasets.add(q.queryThenApply(DatasetRow.class, dataset -> dataset));
                default -> q.queryThenAccept(DatasetRow.class, datasets::add);
            }

            assertEquals(1, datasets.size(), "method " + method);
            assertEquals(1, datasets.get(0).size(), "method " + method);
            assertEquals(List.of("id", "name"), datasets.get(0).columnNames(), "method " + method);
            assertEquals(Integer.valueOf(7), datasets.get(0).get(0, 0), "method " + method);
            assertEquals("seven", datasets.get(0).get(0, 1), "method " + method);
            assertFalse(q.isClosed, "method " + method);
            q.close();
        }
    }

    /** Counts the connections a data source has handed out and not yet got back. */
    private static DataSource countingDataSource(final DataSource delegate, final AtomicInteger openConnections) {
        return (DataSource) Proxy.newProxyInstance(AbstractQueryInvalidClassArgumentCloseTest.class.getClassLoader(), new Class<?>[] { DataSource.class },
                (proxy, method, args) -> {
                    try {
                        if (!"getConnection".equals(method.getName())) {
                            return method.invoke(delegate, args);
                        }

                        final Connection conn = (Connection) method.invoke(delegate, args);
                        openConnections.incrementAndGet();

                        return Proxy.newProxyInstance(AbstractQueryInvalidClassArgumentCloseTest.class.getClassLoader(), new Class<?>[] { Connection.class },
                                (connProxy, connMethod, connArgs) -> {
                                    if ("close".equals(connMethod.getName()) && !conn.isClosed()) {
                                        openConnections.decrementAndGet();
                                    }

                                    try {
                                        return connMethod.invoke(conn, connArgs);
                                    } catch (final InvocationTargetException e) {
                                        throw e.getCause();
                                    }
                                });
                    } catch (final InvocationTargetException e) {
                        throw e.getCause();
                    }
                });
    }

    // A query prepared from a data source holds a connection until it is closed: the rejected call must release it, since
    // the caller of a one-shot query has nothing else to close.
    @Test
    void nonBeanClassReleasesTheConnectionOfADataSourceQuery() throws SQLException {
        final JdbcDataSource h2 = new JdbcDataSource();
        h2.setURL("jdbc:h2:mem:aq_invalid_class_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");
        final AtomicInteger openConnections = new AtomicInteger();
        final DataSource ds = countingDataSource(h2, openConnections);

        try {
            try (Connection conn = h2.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("CREATE TABLE aq_row (id INT PRIMARY KEY, name VARCHAR(20))");
                st.execute("INSERT INTO aq_row VALUES (1, 'a'), (2, 'b')");
            }

            for (int method = 0; method < 4; method++) {
                final PreparedQuery q = JdbcUtil.prepareQuery(ds, "SELECT id, name FROM aq_row ORDER BY id");
                assertEquals(1, openConnections.get(), "method " + method);
                final int m = method;

                assertThrows(IllegalArgumentException.class, () -> runEntityMethod(q, m, String.class), "method " + method);

                assertTrue(q.isClosed, "method " + method);
                assertEquals(0, openConnections.get(), "method " + method);
            }

            // A bean class reads the rows and releases the connection as before.
            assertEquals(2, JdbcUtil.prepareQuery(ds, "SELECT id, name FROM aq_row ORDER BY id").query(DatasetRow.class).size());
            assertEquals(0, openConnections.get());
        } finally {
            try (Connection conn = h2.getConnection();
                 Statement st = conn.createStatement()) {
                st.execute("SHUTDOWN");
            }
        }
    }

    // setParameters(Collection, Class) and setParametersFrom(int, Collection, Class): a failure to resolve the element Type
    // closes the query (it stayed open, unlike the other invalid arguments of these methods and unlike
    // addBatchParameters(Collection, Class)), also for an empty collection; a close failure is attached as suppressed.
    @Test
    void elementTypeResolutionFailureClosesTheQuery() throws SQLException {
        final IllegalArgumentException runtimeFailure = new IllegalArgumentException("malformed type handler");
        final java.io.IOException undeclaredFailure = new java.io.IOException("undeclared");

        for (final Throwable failure : new Throwable[] { runtimeFailure, undeclaredFailure }) {
            for (int overload = 0; overload < 4; overload++) {
                final PreparedStatement stmt = Mockito.mock(PreparedStatement.class);
                final LinkageError closeFailure = new LinkageError("close failed " + overload);
                doThrow(closeFailure).when(stmt).close();
                final AtomicInteger handlerRuns = new AtomicInteger();
                final TestQuery q = new TestQuery(stmt).closeAfterExecution(false).onClose(handlerRuns::incrementAndGet);
                final int o = overload;
                final List<UnresolvableParameterValue> values = List.of(new UnresolvableParameterValue());

                try (MockedStatic<Type> types = Mockito.mockStatic(Type.class, Mockito.CALLS_REAL_METHODS)) {
                    types.when(() -> Type.of(UnresolvableParameterValue.class)).thenAnswer(inv -> {
                        throw failure;
                    });

                    final Throwable thrown = assertThrows(Throwable.class, () -> {
                        switch (o) {
                            case 0 -> q.setParameters(values, UnresolvableParameterValue.class);
                            case 1 -> q.setParametersFrom(2, values, UnresolvableParameterValue.class);
                            case 2 -> q.setParameters(List.<UnresolvableParameterValue> of(), UnresolvableParameterValue.class);
                            default -> q.setParametersFrom(2, List.<UnresolvableParameterValue> of(), UnresolvableParameterValue.class);
                        }
                    });

                    assertSame(failure, thrown, "overload " + o);
                }

                assertTrue(q.isClosed, "overload " + overload);
                assertEquals(1, handlerRuns.get(), "overload " + overload);
                verify(stmt).close();
                verify(stmt, never()).setObject(anyInt(), any());
                verify(stmt, never()).setString(anyInt(), anyString());
                assertTrue(Arrays.asList(failure.getSuppressed()).contains(closeFailure), "overload " + overload);
            }
        }
    }

    // A resolvable type binds every element, including null, through that type and leaves the query open.
    @Test
    void resolvableElementTypeStillBindsThroughThatType() throws SQLException {
        query.setParameters(Arrays.asList("a", null), String.class);
        query.setParametersFrom(3, List.of(5), Integer.class);

        verify(preparedStatement).setString(1, "a");
        verify(preparedStatement).setString(2, null);
        verify(preparedStatement).setInt(3, 5);
        assertFalse(query.isClosed);
        verify(preparedStatement, never()).close();
    }
}
