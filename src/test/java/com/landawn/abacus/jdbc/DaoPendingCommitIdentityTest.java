package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.ConnectionHolder;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.RefreshCache;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;

@Tag("2025")
@Tag("integration")
class DaoPendingCommitIdentityTest {
    @Table(name = "pending_commits")
    public static final class Item {
        @Id
        public long id;
    }

    public interface ItemDao extends NonUpdateCrudDao<Item, Long, ItemDao> {
        @CacheResult(enabled = true)
        @Query("SELECT COUNT(*) FROM pending_commits")
        int countItems() throws SQLException;

        @RefreshCache
        @Query("INSERT INTO pending_commits (id) VALUES (?)")
        void addItem(long id) throws SQLException;
    }

    private static final class EqualHolder extends ConnectionHolder {
        EqualHolder(final Connection connection) {
            super(connection, true);
        }

        @Override
        public boolean equals(final Object other) {
            return other instanceof EqualHolder;
        }

        @Override
        public int hashCode() {
            return 1;
        }
    }

    @Test
    void aCompletedHolderCannotReleaseAnEqualHoldersPendingCommit() throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:pending_commits_" + UUID.randomUUID());
        try (Connection a = source.getConnection();
             Connection b = source.getConnection();
             Statement create = a.createStatement()) {
            create.execute("CREATE TABLE pending_commits (id BIGINT PRIMARY KEY)");
            final ItemDao dao = JdbcUtil.createDao(ItemDao.class, source, JdbcUtil.DaoCreationOptions.builder().cache(Jdbc.DaoCache.createByMap()).build());
            a.setAutoCommit(false);
            b.setAutoCommit(false);

            // Simulate two Spring transactions with synchronization disabled. Their holders are
            // the only completion signals available to a read outside either transaction.
            final EqualHolder first = new EqualHolder(a);
            final EqualHolder second = new EqualHolder(b);
            try {
                addItem(dao, first, 1);
                addItem(dao, second, 2);

                a.commit();
                first.clear();
                assertEquals(1, dao.countItems());

                b.commit();
                second.clear();
                assertEquals(2, dao.countItems(), "The earlier read could see only one committed row and must not populate the cache");
            } finally {
                first.clear();
                second.clear();
            }
        }
    }

    private static void addItem(final ItemDao dao, final ConnectionHolder holder, final long id) throws SQLException {
        TransactionSynchronizationManager.bindResource(dao.dataSource(), holder);
        try {
            dao.addItem(id);
        } finally {
            TransactionSynchronizationManager.unbindResource(dao.dataSource());
        }
    }
}
