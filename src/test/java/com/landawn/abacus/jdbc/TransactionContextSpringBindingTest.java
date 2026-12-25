package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;

import java.sql.Connection;
import java.sql.SQLException;

import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.core.InfrastructureProxy;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.jdbc.datasource.DelegatingDataSource;
import org.springframework.jdbc.datasource.TransactionAwareDataSourceProxy;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.landawn.abacus.TestBase;

class TransactionContextSpringBindingTest extends TestBase {
    private static final class Alias extends DelegatingDataSource implements InfrastructureProxy {
        Alias(final DataSource target) {
            super(target);
        }

        @Override
        public Object getWrappedObject() {
            return getTargetDataSource();
        }
    }

    private final DataSource target = mock(DataSource.class);
    private final TransactionAwareDataSourceProxy middle = new TransactionAwareDataSourceProxy(target);
    private final TransactionAwareDataSourceProxy outer = new TransactionAwareDataSourceProxy(middle);
    private final DataSource other = mock(DataSource.class);
    private final Connection connection = mock(Connection.class);
    private final ConnectionHolder outerHolder = new ConnectionHolder(connection);
    private final ConnectionHolder middleHolder = new ConnectionHolder(connection);
    private final ConnectionHolder targetHolder = new ConnectionHolder(connection);

    private TransactionContext capture(final DataSource source) throws SQLException {
        TransactionSynchronizationManager.bindResource(source, outerHolder);
        TransactionSynchronizationManager.bindResource(middle, middleHolder);
        TransactionSynchronizationManager.bindResource(target, targetHolder);
        try {
            return new TransactionContext(source, connection, IsolationLevel.DEFAULT, SqlTransaction.CreatedBy.JDBC_UTIL, false, false,
                    new JdbcUtil.SpringBinding(source, target, outerHolder));
        } finally {
            TransactionSynchronizationManager.unbindResource(target);
            TransactionSynchronizationManager.unbindResource(middle);
            TransactionSynchronizationManager.unbindResource(source);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void anotherSourceCanShareAnyLayerOfTheCapturedBinding(final boolean alias) throws SQLException {
        final DataSource source = alias ? new Alias(outer) : outer;
        final TransactionContext context = capture(source);
        // A suspended transaction keeps its own holders even if Spring rebinds an alias
        // to the same physical connection under a different holder.
        final ConnectionHolder replacement = new ConnectionHolder(connection);
        TransactionSynchronizationManager.bindResource(middle, replacement);
        try {
            for (final ConnectionHolder held : new ConnectionHolder[] { outerHolder, middleHolder, targetHolder }) {
                assertTrue(context.sharesLocalSpringResource(other, held, null));
                assertTrue(context.sharesLocalSpringResource(other, null, held));
            }
            assertFalse(context.sharesLocalSpringResource(source, outerHolder, targetHolder));
            assertFalse(context.sharesLocalSpringResource(other, replacement, replacement));
        } finally {
            TransactionSynchronizationManager.unbindResource(middle);
        }
    }

    @Test
    void retargetedProxiesCannotIntroduceHoldersOrTrapTheLookupInACycle() throws SQLException {
        final TransactionContext context = capture(outer);
        final ConnectionHolder unrelated = new ConnectionHolder(connection);
        final TransactionAwareDataSourceProxy added = new TransactionAwareDataSourceProxy(middle);
        middle.setTargetDataSource(added);
        assertFalse(context.sharesLocalSpringResource(other, unrelated, null));
        middle.setTargetDataSource(outer);
        assertFalse(context.sharesLocalSpringResource(other, unrelated, null));
        middle.setTargetDataSource(null);
        assertFalse(context.sharesLocalSpringResource(other, unrelated, null));
    }

    @Test
    void missingProxySupportAfterCaptureDoesNotMaskAnExactHolderMatch() throws SQLException {
        final TransactionContext context = capture(outer);
        middle.setTargetDataSource(new TransactionAwareDataSourceProxy(target) {
            @Override
            public DataSource getTargetDataSource() {
                throw new NoClassDefFoundError("optional adapter");
            }
        });
        assertTrue(context.sharesLocalSpringResource(other, middleHolder, null));
        assertFalse(context.sharesLocalSpringResource(other, new ConnectionHolder(connection), null));
    }
}
