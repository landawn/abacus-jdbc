package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.exception.DuplicateResultException;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.query.Filters;

/** How an upsert merges into the loaded row and which rows its UPDATE addresses. */
@Tag("integration")
class DaoUpsertMergeAndUpdateTest extends TestBase {
    private JdbcDataSource ds;
    private Connection keeper;

    @BeforeEach
    void openDatabase() throws SQLException {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:upsert_merge_" + UUID.randomUUID());
        keeper = ds.getConnection();
    }

    @AfterEach
    void closeDatabase() throws SQLException {
        keeper.close();
    }

    private void execute(final String sql) throws SQLException {
        try (Statement stmt = keeper.createStatement()) {
            stmt.execute(sql);
        }
    }

    @Table("log_line")
    public static class LogLine {
        private String code;
        private String text;

        public String getCode() {
            return code;
        }

        public void setCode(final String code) {
            this.code = code;
        }

        public String getText() {
            return text;
        }

        public void setText(final String text) {
            this.text = text;
        }
    }

    /** Adds a stored-nowhere property and a computed getter to the DAO's entity class. */
    public static class TaggedLogLine extends LogLine {
        private String tag = "tag";

        public String getTag() {
            return tag;
        }

        public void setTag(final String tag) {
            this.tag = tag;
        }

        public String getLabel() {
            return getCode() + ":" + tag;
        }
    }

    public interface LogLineDao extends Dao<LogLine, LogLineDao> {
    }

    public interface UncheckedLogLineDao extends UncheckedDao<LogLine, UncheckedLogLineDao> {
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void entityWithoutIdMergesTheKnownPropertiesAndUpdatesByTheCondition(final boolean unchecked, final boolean byMatchPropNames) throws SQLException {
        execute("CREATE TABLE log_line(code VARCHAR_IGNORECASE(10), text VARCHAR(10))");
        execute("INSERT INTO log_line VALUES('ABC','old'),('x','other')");
        final Dao<LogLine, ?> dao = unchecked ? JdbcUtil.createDao(UncheckedLogLineDao.class, ds) : JdbcUtil.createDao(LogLineDao.class, ds);
        final TaggedLogLine input = new TaggedLogLine();
        input.setCode("abc");
        input.setText("new");

        final LogLine saved = byMatchPropNames ? dao.upsert(input, List.of("code")) : dao.upsert(input, Filters.eq("code", "abc"));

        // Only matching by property names keeps the stored spelling. A condition doesn't say which properties it matched.
        final String expectedCode = byMatchPropNames ? "ABC" : "abc";
        assertEquals(expectedCode + "/new", saved.getCode() + "/" + saved.getText());
        assertEquals(List.of(expectedCode + "/new", "x/other"),
                dao.list(Filters.expr("1 = 1 ORDER BY code")).stream().map(it -> it.getCode() + "/" + it.getText()).toList());
    }

    @Table("item")
    public static class Item {
        @Id
        private Long id;
        private String name;

        public Item() {
        }

        Item(final Long id, final String name) {
            this.id = id;
            this.name = name;
        }

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public interface ItemDao extends Dao<Item, ItemDao> {
    }

    public interface UncheckedItemDao extends UncheckedDao<Item, UncheckedItemDao> {
    }

    public interface ItemCrudDao extends CrudDao<Item, Long, ItemCrudDao> {
    }

    public interface UncheckedItemCrudDao extends UncheckedCrudDao<Item, Long, UncheckedItemCrudDao> {
    }

    @ParameterizedTest
    @CsvSource({ "false,false", "false,true", "true,false", "true,true" })
    void updateOfSeveralRowsSharingTheLoadedIdIsRejected(final boolean unchecked, final boolean crud) throws SQLException {
        execute("CREATE TABLE item(id BIGINT, name VARCHAR(10))");
        execute("INSERT INTO item VALUES(1,'a'),(1,'b')");
        final Dao<Item, ?> dao = crud ? crudDao(unchecked) : unchecked ? JdbcUtil.createDao(UncheckedItemDao.class, ds) : JdbcUtil.createDao(ItemDao.class, ds);

        final DuplicateResultException failure = assertThrows(DuplicateResultException.class, () -> dao.upsert(new Item(null, "new"), Filters.eq("name", "a")));

        assertTrue(failure.getMessage().contains("ID properties [id]"), failure.getMessage());
    }

    private CrudDao<Item, Long, ?> crudDao(final boolean unchecked) {
        return unchecked ? JdbcUtil.createDao(UncheckedItemCrudDao.class, ds) : JdbcUtil.createDao(ItemCrudDao.class, ds);
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void writesOfAnEntityWithANullIdChangeNoRow(final boolean unchecked) throws SQLException {
        execute("CREATE TABLE item(id BIGINT, name VARCHAR(10))");
        execute("INSERT INTO item VALUES(NULL,'a'),(1,'b')");
        final CrudDao<Item, Long, ?> dao = crudDao(unchecked);
        final Item input = new Item(null, "new");

        assertEquals(0, dao.update(input));
        assertEquals(0, dao.update(input, List.of("name")));
        assertEquals(0, dao.batchUpdate(List.of(input, input)));
        assertEquals(0, dao.delete(input));
        assertEquals(0, dao.batchDelete(List.of(input, input)));
        assertEquals(List.of("a", "b"), dao.list(Filters.expr("1 = 1 ORDER BY name")).stream().map(Item::getName).toList());
    }
}
