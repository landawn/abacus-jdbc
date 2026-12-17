package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.util.stream.ObjIteratorEx;

/**
 * Closing a never-consumed iterator of {@link JdbcUtil#iterateAllResultSets(Statement, boolean)} over a buffered (not MySQL
 * streaming) statement: the undelivered current result is closed only while the statement is open.
 */
class JdbcUtilAllResultSetsClosedStatementTest extends TestBase {

    // A closed statement has already closed its result; asking it for that result fails, which used to be logged as a
    // failure to close the unconsumed result set.
    @Test
    void closeDoesNotAskAClosedStatementForItsUnconsumedResult() throws SQLException {
        final Statement stmt = mock(Statement.class);
        when(stmt.isClosed()).thenReturn(true);
        when(stmt.getResultSet()).thenThrow(new SQLException("Statement is closed"));

        final ObjIteratorEx<ResultSet> iter = JdbcUtil.iterateAllResultSets(stmt, true);
        iter.closeResource();

        verify(stmt, never()).getResultSet();
        assertFalse(iter.hasNext());
    }

    @Test
    void closeStillClosesTheUnconsumedResultOfAnOpenStatement() throws SQLException {
        final Statement stmt = mock(Statement.class);
        final ResultSet current = mock(ResultSet.class);
        when(stmt.getResultSet()).thenReturn(current);

        final ObjIteratorEx<ResultSet> iter = JdbcUtil.iterateAllResultSets(stmt, true);
        iter.closeResource();

        verify(current).close();
        assertFalse(iter.hasNext());
    }
}
