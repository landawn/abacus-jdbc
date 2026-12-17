package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.util.Throwables;

/**
 * {@code run/callWithSqlLogDisabled} and {@code run/callIgnoringSpringTransaction} accept a callback that throws any
 * {@code Throwable}, like the transaction wrappers ({@code runInTransaction}, {@code callOutsideTransaction}, ...). They
 * used to bound it by {@code Exception}, so such a callback did not compile with them.
 */
class JdbcUtilThrowableCallbackBoundTest extends TestBase {

    private static final class CheckedThrowable extends Throwable {
        private static final long serialVersionUID = 1L;

        CheckedThrowable() {
            super("checked, not an Exception");
        }
    }

    @Test
    void sqlLogDisabledWrappersPropagateACheckedThrowableAndRestoreTheLog() {
        final boolean enabled = JdbcUtil.isSqlLogEnabled();
        final CheckedThrowable failure = new CheckedThrowable();
        final Throwables.Runnable<CheckedThrowable> runnable = () -> {
            throw failure;
        };
        final Throwables.Callable<String, CheckedThrowable> callable = () -> {
            throw failure;
        };

        assertSame(failure, assertThrows(CheckedThrowable.class, () -> JdbcUtil.runWithSqlLogDisabled(runnable)));
        assertEquals(enabled, JdbcUtil.isSqlLogEnabled());
        assertSame(failure, assertThrows(CheckedThrowable.class, () -> JdbcUtil.callWithSqlLogDisabled(callable)));
        assertEquals(enabled, JdbcUtil.isSqlLogEnabled());
    }

    @Test
    void ignoringSpringTransactionWrappersPropagateACheckedThrowable() throws CheckedThrowable {
        final CheckedThrowable failure = new CheckedThrowable();
        final Throwables.Runnable<CheckedThrowable> runnable = () -> {
            throw failure;
        };
        final Throwables.Callable<String, CheckedThrowable> callable = () -> {
            throw failure;
        };

        assertSame(failure, assertThrows(CheckedThrowable.class, () -> JdbcUtil.runIgnoringSpringTransaction(runnable)));
        assertSame(failure, assertThrows(CheckedThrowable.class, () -> JdbcUtil.callIgnoringSpringTransaction(callable)));
        assertEquals("ok", JdbcUtil.<String, CheckedThrowable> callIgnoringSpringTransaction(() -> "ok"));
    }
}
