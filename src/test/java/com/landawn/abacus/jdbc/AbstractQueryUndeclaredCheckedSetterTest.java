package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.sql.SQLException;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.stubbing.Answer;

/**
 * The statement setters of {@link AbstractQuery} (and {@code addBatch()}) facing a checked exception the driver throws without
 * declaring it (Kotlin, a sneaky throw): as for a {@link SQLException}, the query is closed (running the close handler that
 * releases a data-source query's connection) and the exception is rethrown as itself. 4.10.0 left the query open.
 */
class AbstractQueryUndeclaredCheckedSetterTest extends AbstractQueryTestSupport {

    @ParameterizedTest(name = "failing call: {0}")
    @ValueSource(strings = { "addBatch", "setFetchDirection", "setFetchSize", "setMaxFieldSize", "setMaxRows", "setLargeMaxRows", "setQueryTimeout",
            "configureForLargeResult" })
    void undeclaredCheckedExceptionClosesQueryAndIsRethrownAsItself(final String failingCall) throws SQLException {
        final IOException failure = new IOException(failingCall + " failed, undeclared");
        final Answer<Object> fail = invocation -> {
            throw failure;
        };
        final AtomicInteger connectionReleases = new AtomicInteger();
        query.onClose(connectionReleases::incrementAndGet);

        switch (failingCall) {
            case "addBatch" -> doAnswer(fail).when(preparedStatement).addBatch();
            case "setFetchDirection" -> doAnswer(fail).when(preparedStatement).setFetchDirection(anyInt());
            case "setFetchSize" -> doAnswer(fail).when(preparedStatement).setFetchSize(anyInt());
            case "setMaxFieldSize" -> doAnswer(fail).when(preparedStatement).setMaxFieldSize(anyInt());
            case "setMaxRows" -> doAnswer(fail).when(preparedStatement).setMaxRows(anyInt());
            case "setLargeMaxRows" -> doAnswer(fail).when(preparedStatement).setLargeMaxRows(anyLong());
            case "setQueryTimeout" -> doAnswer(fail).when(preparedStatement).setQueryTimeout(anyInt());
            case "configureForLargeResult" -> when(preparedStatement.getFetchSize()).thenAnswer(fail);
            default -> throw new AssertionError(failingCall);
        }

        final Throwable thrown = assertThrows(Throwable.class, () -> {
            switch (failingCall) {
                case "addBatch" -> query.addBatch();
                case "setFetchDirection" -> query.setFetchDirection(FetchDirection.FORWARD);
                case "setFetchSize" -> query.setFetchSize(500);
                case "setMaxFieldSize" -> query.setMaxFieldSize(400);
                case "setMaxRows" -> query.setMaxRows(500);
                case "setLargeMaxRows" -> query.setLargeMaxRows(500L);
                case "setQueryTimeout" -> query.setQueryTimeout(60);
                case "configureForLargeResult" -> query.configureForLargeResult();
                default -> throw new AssertionError(failingCall);
            }
        });

        assertSame(failure, thrown);
        assertEquals(0, thrown.getSuppressed().length);
        assertTrue(query.isClosed);
        assertEquals(1, connectionReleases.get());
        verify(preparedStatement).close();
    }

    // The same calls with a declared SQLException, for comparison: also closed, also rethrown as itself.
    @ParameterizedTest(name = "failing call: {0}")
    @ValueSource(strings = { "addBatch", "setMaxRows", "configureForLargeResult" })
    void sqlExceptionClosesQueryAndIsRethrownAsItself(final String failingCall) throws SQLException {
        final SQLException failure = new SQLException(failingCall + " failed");
        final AtomicInteger connectionReleases = new AtomicInteger();
        query.onClose(connectionReleases::incrementAndGet);

        switch (failingCall) {
            case "addBatch" -> org.mockito.Mockito.doThrow(failure).when(preparedStatement).addBatch();
            case "setMaxRows" -> org.mockito.Mockito.doThrow(failure).when(preparedStatement).setMaxRows(anyInt());
            case "configureForLargeResult" -> when(preparedStatement.getFetchSize()).thenThrow(failure);
            default -> throw new AssertionError(failingCall);
        }

        final SQLException thrown = assertThrows(SQLException.class, () -> {
            switch (failingCall) {
                case "addBatch" -> query.addBatch();
                case "setMaxRows" -> query.setMaxRows(500);
                case "configureForLargeResult" -> query.configureForLargeResult();
                default -> throw new AssertionError(failingCall);
            }
        });

        assertSame(failure, thrown);
        assertTrue(query.isClosed);
        assertEquals(1, connectionReleases.get());
    }
}
