package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.AdditionalAnswers.delegatesTo;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.util.Dataset;

@Tag("integration")
class JdbcUtilResultMappingIntegrationTest extends JdbcUtilTestSupport {

    // A wrapper can move the real cursor before reporting an absolute() failure. The fallback must
    // count from the original row and leave next() at the same place as ordinary forward iteration.
    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2, 3, 4, 5, 6, 20 })
    void skipRecoversFromFailedAbsoluteThatAlreadyMovedTheCursor(final int movedTo) throws Exception {
        try (Connection conn = JdbcUtil.createConnection("jdbc:h2:mem:skipAfterMove", "sa", "");
             Statement stmt = conn.createStatement(ResultSet.TYPE_SCROLL_INSENSITIVE, ResultSet.CONCUR_READ_ONLY);
             ResultSet rs = stmt.executeQuery("select x from system_range(1, 5) order by x")) {
            assertTrue(rs.absolute(2));
            final ResultSet wrapper = mock(ResultSet.class, delegatesTo(rs));
            doAnswer(call -> {
                rs.absolute(movedTo);
                throw new SQLException("positioning failed after moving");
            }).when(wrapper).absolute(anyInt());

            if (movedTo == 20) {
                assertEquals(3, JdbcUtil.skip(wrapper, 20));
                assertTrue(rs.isAfterLast());
            } else {
                assertEquals(2, JdbcUtil.skip(wrapper, 2));
                assertTrue(rs.next());
                assertEquals(5, rs.getInt(1));
            }
        }
    }

    @Test
    @DisplayName("skip(): H2 forward-only cursor past the end reports the rows actually consumed and keeps absolute() enabled")
    public void testSkip_H2ForwardOnly_PastEnd_ReportsConsumedRows() throws Exception {
        final List<Class<?>> resultSetClasses = new ArrayList<>();

        try (Connection conn = JdbcUtil.createConnection("jdbc:h2:mem:skipForwardOnly" + System.nanoTime(), "sa", "")) {
            JdbcUtil.execute(conn, "CREATE TABLE skip_fwd (id INT PRIMARY KEY)");

            for (int i = 1; i <= 10; i++) {
                JdbcUtil.executeUpdate(conn, "INSERT INTO skip_fwd VALUES (?)", i);
            }

            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery("SELECT id FROM skip_fwd ORDER BY id")) {
                resultSetClasses.add(rs.getClass());
                assertEquals(ResultSet.TYPE_FORWARD_ONLY, rs.getType());
                assertEquals(3, JdbcUtil.skip(rs, 3));
                assertEquals(7, JdbcUtil.skip(rs, 100L));
                assertTrue(rs.isAfterLast());
                assertEquals(0, JdbcUtil.skip(rs, 5L));
            }

            try (Statement stmt = conn.createStatement(ResultSet.TYPE_SCROLL_INSENSITIVE, ResultSet.CONCUR_READ_ONLY);
                 ResultSet rs = stmt.executeQuery("SELECT id FROM skip_fwd ORDER BY id")) {
                resultSetClasses.add(rs.getClass());
                assertEquals(3, JdbcUtil.skip(rs, 3));
                assertEquals(7, JdbcUtil.skip(rs, 100L));
                assertTrue(rs.isAfterLast());
            }

            for (final Class<?> resultSetClass : resultSetClasses) {
                assertFalse(JdbcUtil.isRecordedAsAbsoluteNotSupported(resultSetClass), "H2 result sets must not be blacklisted for absolute()");
            }
        }
    }

    @Test
    @DisplayName("Dataset extraction: SELECT * over a join whose tables share column names renames the later duplicates")
    public void testDatasetExtraction_H2JoinWithDuplicateLabels() throws Exception {
        try (Connection conn = JdbcUtil.createConnection("jdbc:h2:mem:duplicateLabels" + System.nanoTime(), "sa", "")) {
            JdbcUtil.execute(conn, "CREATE TABLE dup_a (id INT PRIMARY KEY, name VARCHAR(20))");
            JdbcUtil.execute(conn, "CREATE TABLE dup_b (id INT PRIMARY KEY, a_id INT, name VARCHAR(20))");
            JdbcUtil.executeUpdate(conn, "INSERT INTO dup_a VALUES (1, 'a1')");
            JdbcUtil.executeUpdate(conn, "INSERT INTO dup_b VALUES (10, 1, 'b10')");
            final String sql = "SELECT * FROM dup_a JOIN dup_b ON dup_a.id = dup_b.a_id";
            final List<String> expectedNames = List.of("ID", "NAME", "ID_2", "A_ID", "NAME_2");

            try (Statement stmt = conn.createStatement();
                 ResultSet rs = stmt.executeQuery(sql)) {
                final Dataset dataset = JdbcUtil.extractData(rs);
                assertEquals(expectedNames, dataset.columnNames());
                assertEquals(10, (Integer) dataset.moveToRow(0).get("ID_2"));
                assertEquals("b10", dataset.moveToRow(0).get("NAME_2"));
            }

            final Dataset queried = JdbcUtil.prepareQuery(conn, sql).query();
            assertEquals(expectedNames, queried.columnNames());
            assertEquals(1, queried.size());
            assertEquals(expectedNames, JdbcUtil.prepareQuery(conn, sql).query(Jdbc.ResultExtractor.TO_DATASET).columnNames());
        }
    }
}
