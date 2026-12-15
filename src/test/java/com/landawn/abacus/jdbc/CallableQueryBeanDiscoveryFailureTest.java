package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.sql.CallableStatement;
import java.sql.SQLException;
import java.util.List;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.mockito.MockedStatic;
import org.mockito.Mockito;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.util.Beans;

/**
 * Bean discovery inspects application classes and can itself fail (for example with a {@link NoClassDefFoundError} for a
 * missing member type). The name-based bean binding of a {@link CallableQuery} must then close the query, as for any other
 * binding failure: the check used to run before the cleanup scope, which left the statement open.
 */
class CallableQueryBeanDiscoveryFailureTest extends TestBase {

    public static class ProcedureArguments {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    private static void bind(final CallableQuery query, final boolean withNames, final ProcedureArguments arguments) throws SQLException {
        if (withNames) {
            query.setParameters(arguments, List.of("name"));
        } else {
            query.setParameters(arguments);
        }
    }

    @ParameterizedTest(name = "withNames={0}, closeFails={1}")
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void failingBeanDiscoveryClosesTheQuery(final boolean withNames, final boolean closeFails) throws SQLException {
        final CallableStatement stmt = mock(CallableStatement.class);
        final IllegalStateException closeFailure = new IllegalStateException("close handler failed");
        final NoClassDefFoundError discoveryFailure = new NoClassDefFoundError("a member type of the argument class is missing");
        final ProcedureArguments arguments = new ProcedureArguments();
        arguments.setName("n1");

        final CallableQuery query = new CallableQuery(stmt);
        if (closeFails) {
            // A failing close handler escapes close(); a statement close failure is only logged.
            query.onClose(() -> {
                throw closeFailure;
            });
        }

        try (MockedStatic<Beans> beans = Mockito.mockStatic(Beans.class, Mockito.CALLS_REAL_METHODS)) {
            beans.when(() -> Beans.isBeanClass(ProcedureArguments.class)).thenThrow(discoveryFailure);

            assertSame(discoveryFailure, assertThrows(NoClassDefFoundError.class, () -> bind(query, withNames, arguments)));
        }

        assertTrue(query.isClosed);
        verify(stmt).close();
        verify(stmt, never()).setObject(anyString(), any());
        verify(stmt, never()).setString(anyString(), any());
        if (closeFails) {
            assertEquals(1, discoveryFailure.getSuppressed().length);
            assertSame(closeFailure, discoveryFailure.getSuppressed()[0]);
        } else {
            assertEquals(0, discoveryFailure.getSuppressed().length);
        }
    }
}
