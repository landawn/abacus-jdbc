package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.dao.Dao;
import com.landawn.abacus.util.Tuple.Tuple2;

/**
 * A procedure {@code @Query} with {@code op = QueryOperation.query} and a {@code Tuple2<List<T>, OutParamResult>} return type
 * reads the rows as a list, as in 4.10.0, instead of failing DAO creation.
 */
@Tag("2025")
public class ProcedureTupleQueryListTest {
    @Table("proc_tuple_row")
    public static class Row {
        private String v;

        public String getV() {
            return v;
        }

        public void setV(final String v) {
            this.v = v;
        }
    }

    public interface RowsDao extends Dao<Row, RowsDao> {
        @Query(value = "{call proc_tuple_rows()}", procedure = true, op = QueryOperation.query)
        Tuple2<List<String>, Jdbc.OutParamResult> rows() throws SQLException;

        @Query(value = "{call proc_tuple_rows()}", procedure = true)
        Tuple2<List<String>, Jdbc.OutParamResult> rowsByDefault() throws SQLException;
    }

    public static ResultSet rows(final Connection connection) throws SQLException {
        return connection.createStatement().executeQuery("SELECT 'a' AS v UNION ALL SELECT 'b'");
    }

    private Connection keeper;
    private JdbcDataSource ds;

    @BeforeEach
    void setUp() throws SQLException {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:proc_tuple_query_list;DB_CLOSE_DELAY=-1");
        keeper = ds.getConnection();
        try (Statement statement = keeper.createStatement()) {
            statement.execute("CREATE ALIAS proc_tuple_rows FOR 'com.landawn.abacus.jdbc.ProcedureTupleQueryListTest.rows'");
        }
    }

    @AfterEach
    void tearDown() throws SQLException {
        try (Statement statement = keeper.createStatement()) {
            statement.execute("SHUTDOWN");
        } finally {
            keeper.close();
        }
    }

    @Test
    void queryOperationWithAListTypedFirstElementReadsTheRows() throws SQLException {
        final RowsDao dao = JdbcUtil.createDao(RowsDao.class, ds);

        assertEquals(List.of("a", "b"), dao.rows()._1);
        assertEquals(dao.rowsByDefault()._1, dao.rows()._1);
    }
}
