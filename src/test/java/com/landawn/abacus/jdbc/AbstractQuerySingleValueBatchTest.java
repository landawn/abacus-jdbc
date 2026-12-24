package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

/** Single-value batch rows bind position 1 only, whatever mix of nulls and value types the batch holds. */
@Tag("integration")
class AbstractQuerySingleValueBatchTest extends TestBase {

    @Test
    void mixedNullsAndTypesEachBecomeOneRowAndKeepTheOtherPositions() throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:single_value_batch");
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE t(seq INT AUTO_INCREMENT PRIMARY KEY, v VARCHAR(20), tag VARCHAR(20))");

            final List<Object> rows = Arrays.asList(null, "a", null, "b", 5, 'c');
            final int[] counts = JdbcUtil.prepareQuery(conn, "INSERT INTO t(v, tag) VALUES (?, ?)")
                    .setString(2, "kept")
                    .addBatchParameters(rows.iterator())
                    .batchUpdate();

            assertArrayEquals(new int[] { 1, 1, 1, 1, 1, 1 }, counts);
            assertEquals(Arrays.asList(null, "a", null, "b", "5", "c"),
                    JdbcUtil.prepareQuery(conn, "SELECT v FROM t WHERE tag = 'kept' ORDER BY seq").list(rs -> rs.getString(1)));
        }
    }

    @Test
    void singleElementBatchAddsExactlyOneRow() throws Exception {
        try (Connection conn = DriverManager.getConnection("jdbc:h2:mem:single_value_batch_one");
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE TABLE t(v VARCHAR(20))");

            JdbcUtil.prepareQuery(conn, "INSERT INTO t(v) VALUES (?)").addBatchParameters(List.of("only").iterator()).batchUpdate();

            assertEquals(List.of("only"), JdbcUtil.prepareQuery(conn, "SELECT v FROM t").list(String.class));
        }
    }
}
