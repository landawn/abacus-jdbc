package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.JdbcUtil;

/**
 * {@code batchGet} queries the ids chunk by chunk. Two ids the database matches to one row ({@code "abc"} and {@code "ABC"} on
 * a case-insensitive id column) that fell into different chunks made each chunk's query return that row, so it was returned
 * twice; inside one chunk the {@code IN} list returns it once. A row whose id an earlier chunk returned is now skipped, when
 * the id properties are selected (the row can be told only by the id it was read with).
 */
class CrudReadOpsDatabaseEqualIdTest extends TestBase {
    private Connection keeper;
    private JdbcDataSource ds;

    @BeforeEach
    void openDatabase() throws SQLException {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:crud_read_ops_db_equal_id_" + UUID.randomUUID());
        keeper = ds.getConnection();

        try (Statement stmt = keeper.createStatement()) {
            stmt.execute("CREATE TABLE dei_row(id VARCHAR_IGNORECASE(10) PRIMARY KEY, name VARCHAR(20))");
            stmt.execute("INSERT INTO dei_row(id, name) VALUES('abc', 'first'), ('def', 'second')");
        }
    }

    @AfterEach
    void closeDatabase() throws SQLException {
        try (Statement stmt = keeper.createStatement()) {
            stmt.execute("SHUTDOWN");
        } finally {
            keeper.close();
        }
    }

    @Table("dei_row")
    public static class DeiRow {
        @Id
        private String id;
        private String name;

        public String getId() {
            return id;
        }

        public void setId(final String id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public interface DeiRowDao extends CrudDao<DeiRow, String, DeiRowDao> {
    }

    public interface UncheckedDeiRowDao extends UncheckedCrudDao<DeiRow, String, UncheckedDeiRowDao> {
    }

    private CrudReadOps<DeiRow, String, ?> dao(final boolean unchecked) {
        return unchecked ? JdbcUtil.createDao(UncheckedDeiRowDao.class, ds) : JdbcUtil.createDao(DeiRowDao.class, ds);
    }

    private static List<String> ids(final List<DeiRow> rows) {
        return rows.stream().map(DeiRow::getId).sorted().toList();
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void aRowThatIdsOfTwoChunksMatchIsReturnedOnce(final boolean unchecked) throws SQLException {
        final CrudReadOps<DeiRow, String, ?> dao = dao(unchecked);

        // The default selection, and an explicit one naming the id (also in another spelling).
        assertEquals(List.of("abc"), ids(dao.batchGet(List.of("abc", "ABC"), null, 1)));
        assertEquals(List.of("abc"), ids(dao.batchGet(List.of("ABC", "abc", "Abc"), List.of(), 1)));
        assertEquals(List.of("abc"), ids(dao.batchGet(List.of("abc", "ABC"), List.of("name", "id"), 1)));
        assertEquals(List.of("abc"), ids(dao.batchGet(List.of("abc", "ABC"), List.of("name", "ID"), 1)));
        assertEquals(List.of("abc", "def"), ids(dao.batchGet(List.of("ABC", "def", "abc", "DEF"), null, 1)));
        assertEquals(List.of("abc", "def"), ids(dao.batchGet(List.of("ABC", "def", "abc", "DEF"), null, 2)));

        // One chunk: the IN list returns the row once, as before.
        assertEquals(List.of("abc"), ids(dao.batchGet(List.of("abc", "ABC"))));

        // Rows of distinct ids, a missing id, and a null id are kept as they were.
        assertEquals(List.of("abc", "def"), ids(dao.batchGet(Arrays.asList("abc", "zzz", null, "def"), null, 1)));
    }

    // Without the id properties selected, a row can't be told by its id: it is returned once per chunk matching it (documented).
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void withoutTheIdSelectedTheRowIsReturnedOncePerChunk(final boolean unchecked) throws SQLException {
        final CrudReadOps<DeiRow, String, ?> dao = dao(unchecked);

        final List<DeiRow> rows = dao.batchGet(List.of("abc", "ABC"), List.of("name"), 1);

        assertEquals(List.of("first", "first"), rows.stream().map(DeiRow::getName).toList());
        assertEquals(1, dao.batchGet(List.of("abc", "ABC"), List.of("name"), 2).size());
    }

    // count(ids) counts such a row once per query batch: both ids in one batch count it once.
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void countOfIdsInOneBatchCountsTheRowOnce(final boolean unchecked) throws SQLException {
        assertEquals(1, dao(unchecked).count(List.of("abc", "ABC")));
    }
}
