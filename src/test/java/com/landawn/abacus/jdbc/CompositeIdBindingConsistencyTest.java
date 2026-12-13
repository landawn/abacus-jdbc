package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.annotation.Type;
import com.landawn.abacus.jdbc.dao.ReadOnlyCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedReadOnlyCrudDao;
import com.landawn.abacus.util.EnumType;

@Tag("integration")
class CompositeIdBindingConsistencyTest extends TestBase {
    @Table("priority_row")
    @lombok.Data
    public static class PriorityRow {
        @Id
        private Long tenantId;
        @Id
        private Integer priority;
        private String name;
    }

    public enum Priority {
        LOW, MEDIUM, HIGH
    }

    // Only the ID class knows how to encode the enum. The entity sees the stored integer directly.
    public record PriorityId(Long tenantId, @Type(enumerated = EnumType.ORDINAL) Priority priority) {
    }

    interface PriorityDao extends ReadOnlyCrudDao<PriorityRow, PriorityId, PriorityDao> {
    }

    interface UncheckedPriorityDao extends UncheckedReadOnlyCrudDao<PriorityRow, PriorityId, UncheckedPriorityDao> {
    }

    @Test
    void batchReadAndCountBindRecordComponentsLikeSingleKeyLookups() throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:composite_id_binding_" + UUID.randomUUID());

        try (Connection connection = source.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE TABLE priority_row (tenant_id BIGINT, priority INT, name VARCHAR(24), PRIMARY KEY (tenant_id, priority))");
            statement.executeUpdate("INSERT INTO priority_row VALUES (1, 0, 'low'), (1, 2, 'high'), (2, 1, 'other')");

            final PriorityDao checked = JdbcUtil.createDao(PriorityDao.class, source);
            final UncheckedPriorityDao unchecked = JdbcUtil.createDao(UncheckedPriorityDao.class, source);
            final PriorityId key = new PriorityId(1L, Priority.HIGH);
            final List<PriorityId> ids = List.of(key, new PriorityId(1L, Priority.MEDIUM), key);

            final PriorityRow expected = checked.getOrNull(key);
            assertEquals("high", expected.getName());
            assertTrue(unchecked.exists(key));
            assertAll(() -> assertEquals(List.of(expected), checked.batchGet(ids, 1)), () -> assertEquals(1, checked.count(ids)),
                    () -> assertEquals(List.of(expected), unchecked.batchGet(ids)), () -> assertEquals(1, unchecked.count(ids)));
        }
    }
}
