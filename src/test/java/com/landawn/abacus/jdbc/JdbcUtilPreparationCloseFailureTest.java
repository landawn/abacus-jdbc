package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.sql.CallableStatement;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.List;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.landawn.abacus.TestBase;

/**
 * A statement that fails while its parameters are bound (or its batches added) is closed before the failure propagates. An
 * ordinary close failure is suppressed on the binding failure, while a {@link VirtualMachineError} of the close wins, with
 * the binding failure suppressed on it.
 */
class JdbcUtilPreparationCloseFailureTest extends TestBase {

    @ParameterizedTest
    @CsvSource({ "statement,oom", "statement,soe", "statement,ordinary", "call,oom", "call,soe", "call,ordinary", "batchStatement,oom", "batchStatement,soe",
            "batchStatement,ordinary", "batchCall,oom", "batchCall,soe", "batchCall,ordinary" })
    void closeFailureAfterABindingFailureKeepsBothAndLetsAVmErrorWin(final String path, final String closeFailureKind) throws SQLException {
        final Connection conn = mock(Connection.class);
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final CallableStatement call = mock(CallableStatement.class);
        when(conn.prepareStatement(anyString())).thenReturn(stmt);
        when(conn.prepareCall(anyString())).thenReturn(call);

        final SQLException addBatchFailure = new SQLException("addBatch");
        doThrow(addBatchFailure).when(stmt).addBatch();
        doThrow(addBatchFailure).when(call).addBatch();

        final Throwable closeFailure = switch (closeFailureKind) {
            case "oom" -> new OutOfMemoryError("close");
            case "soe" -> new StackOverflowError("close");
            default -> new SQLException("close");
        };
        doThrow(closeFailure).when(stmt).close();
        doThrow(closeFailure).when(call).close();

        // Two placeholders, one value: binding fails before anything reaches the driver. A batch binds and fails on addBatch.
        final String sql = "UPDATE t SET a = ?, b = ?";
        final Throwable thrown = assertThrows(Throwable.class, () -> {
            switch (path) {
                case "statement" -> JdbcUtil.prepareStmt(conn, sql, 1);
                case "call" -> JdbcUtil.prepareCall(conn, sql, 1);
                case "batchStatement" -> JdbcUtil.prepareBatchStmt(conn, "UPDATE t SET a = ?", List.of(1, 2));
                default -> JdbcUtil.prepareBatchCall(conn, "UPDATE t SET a = ?", List.of(1, 2));
            }
        });

        final Throwable bindingFailure;
        if (closeFailure instanceof VirtualMachineError) {
            assertSame(closeFailure, thrown);
            assertEquals(1, closeFailure.getSuppressed().length);
            bindingFailure = closeFailure.getSuppressed()[0];
        } else {
            bindingFailure = thrown;
            assertEquals(List.of(closeFailure), List.of(bindingFailure.getSuppressed()));
        }

        if (path.startsWith("batch")) {
            assertSame(addBatchFailure, bindingFailure);
        } else {
            assertInstanceOf(IllegalArgumentException.class, bindingFailure);
        }

        verify(path.endsWith("all") ? call : stmt, times(1)).close();
    }
}
