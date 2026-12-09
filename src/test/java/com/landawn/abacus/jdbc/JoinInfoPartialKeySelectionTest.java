package com.landawn.abacus.jdbc;

import static com.landawn.abacus.query.Dsl.PSC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudJoinEntityHelper;

import lombok.Data;

/**
 * A batch join load whose selection names only some of a composite join key, one of them under its column spelling
 * ({@code a_id} for {@code aId}): the missing keys are added, the named one is not selected a second time.
 */
public class JoinInfoPartialKeySelectionTest extends TestBase {

    @Data
    @Table("partial_key_parent")
    public static class PartialKeyParent {
        @Id
        private Long id;
        private long aId;
        private long bId;
        private long cId;

        @JoinedBy("aId=aId, bId=bId, cId=cId")
        private List<PartialKeyChild> children;
    }

    @Data
    @Table("partial_key_child")
    public static class PartialKeyChild {
        @Id
        private Long id;
        private long aId;
        private long bId;
        private long cId;
        private String name;
    }

    public interface PartialKeyParentDao
            extends UncheckedCrudDao<PartialKeyParent, Long, PartialKeyParentDao>, UncheckedCrudJoinEntityHelper<PartialKeyParent, Long, PartialKeyParentDao> {
    }

    public interface PartialKeyChildDao extends UncheckedCrudDao<PartialKeyChild, Long, PartialKeyChildDao> {
    }

    private static JoinInfo joinInfo() {
        return JoinInfo.getPropJoinInfo(PartialKeyParentDao.class, PartialKeyParent.class, "partial_key_parent", "children");
    }

    private static List<String> selectColumns(final String sql) {
        return Arrays.asList(sql.substring("SELECT ".length(), sql.indexOf(" FROM ")).split(", "));
    }

    @Test
    public void testBatchSelect_KeySelectedUnderColumnSpelling_NotSelectedTwice_MissingKeysAdded() {
        for (final int batchSize : new int[] { 1, 2 }) {
            final String sql = joinInfo().batchSelectSqlPlan(PSC)._1.apply(List.of("a_id", "name"), batchSize);

            assertEquals(List.of("b_id AS \"bId\"", "c_id AS \"cId\"", "a_id AS \"a_id\"", "name AS \"name\""), selectColumns(sql),
                    "batchSize " + batchSize + ": " + sql);
        }
    }

    @Test
    public void testBatchSelect_AllKeysSelected_SelectionUnchanged() {
        for (final int batchSize : new int[] { 1, 2 }) {
            final String sql = joinInfo().batchSelectSqlPlan(PSC)._1.apply(List.of("name", "C_ID", "a_id", "bId"), batchSize);

            assertEquals(List.of("name AS \"name\"", "c_id AS \"C_ID\"", "a_id AS \"a_id\"", "b_id AS \"bId\""), selectColumns(sql),
                    "batchSize " + batchSize + ": " + sql);
        }
    }

    @Test
    public void testBatchSelect_NoKeySelected_AllKeysAdded() {
        for (final int batchSize : new int[] { 1, 2 }) {
            final String sql = joinInfo().batchSelectSqlPlan(PSC)._1.apply(List.of("name"), batchSize);

            assertEquals(List.of("a_id AS \"aId\"", "b_id AS \"bId\"", "c_id AS \"cId\"", "name AS \"name\""), selectColumns(sql),
                    "batchSize " + batchSize + ": " + sql);
        }
    }

    // 201 parents: the DAO loads a chunk of 200 (batchSize > 1) and a chunk of 1 (batchSize == 1).
    @Tag("integration")
    @Test
    public void testLoadJoinEntities_PartialKeySelection_MatchesRowsBackToEntities() throws Exception {
        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:join_partial_key_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        try (Connection conn = ds.getConnection();
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE partial_key_parent (id BIGINT PRIMARY KEY, a_id BIGINT, b_id BIGINT, c_id BIGINT)");
            stmt.execute("CREATE TABLE partial_key_child (id BIGINT PRIMARY KEY, a_id BIGINT, b_id BIGINT, c_id BIGINT, name VARCHAR(32))");

            final int parentCount = JdbcUtil.DEFAULT_BATCH_SIZE + 1;

            try (PreparedStatement parentInsert = conn.prepareStatement("INSERT INTO partial_key_parent VALUES (?, ?, ?, ?)");
                 PreparedStatement childInsert = conn.prepareStatement("INSERT INTO partial_key_child VALUES (?, ?, ?, ?, ?)")) {
                for (int i = 0; i < parentCount; i++) {
                    // Same aId for every parent: only bId/cId (the keys the caller did not select) tell them apart.
                    parentInsert.setLong(1, i);
                    parentInsert.setLong(2, 7);
                    parentInsert.setLong(3, i + 1L);
                    parentInsert.setLong(4, (i + 1L) * 10);
                    parentInsert.addBatch();

                    for (int k = 0; k < 2; k++) {
                        childInsert.setLong(1, i * 2L + k);
                        childInsert.setLong(2, 7);
                        childInsert.setLong(3, i + 1L);
                        childInsert.setLong(4, (i + 1L) * 10);
                        childInsert.setString(5, "c" + i + "_" + k);
                        childInsert.addBatch();
                    }
                }

                parentInsert.executeBatch();
                childInsert.executeBatch();
            }

            // The batchSize == 1 SQL runs as built: exactly one a_id column next to the added keys.
            try (PreparedStatement ps = conn.prepareStatement(joinInfo().batchSelectSqlPlan(PSC)._1.apply(List.of("a_id", "name"), 1))) {
                ps.setLong(1, 7);
                ps.setLong(2, 3);
                ps.setLong(3, 30);

                try (ResultSet rs = ps.executeQuery()) {
                    assertEquals(4, rs.getMetaData().getColumnCount());
                }
            }

            final PartialKeyParentDao parentDao = JdbcUtil.createDao(PartialKeyParentDao.class, ds);
            JdbcUtil.createDao(PartialKeyChildDao.class, ds);

            final List<PartialKeyParent> parents = new ArrayList<>(parentDao.list(com.landawn.abacus.query.Filters.alwaysTrue()));
            parents.sort((x, y) -> Long.compare(x.getId(), y.getId()));
            assertEquals(parentCount, parents.size());

            parentDao.loadJoinEntities(parents, "children", List.of("a_id", "name"));

            for (final PartialKeyParent parent : parents) {
                final int i = parent.getId().intValue();
                assertNotNull(parent.getChildren(), "parent " + i);

                final List<String> names = new ArrayList<>();

                for (final PartialKeyChild child : parent.getChildren()) {
                    assertEquals(7, child.getAId());
                    assertEquals(i + 1L, child.getBId());
                    assertEquals((i + 1L) * 10, child.getCId());
                    names.add(child.getName());
                }

                names.sort(null);
                assertEquals(List.of("c" + i + "_0", "c" + i + "_1"), names, "parent " + i);
            }
        }
    }
}
