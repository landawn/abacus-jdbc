package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.util.Beans;

/**
 * {@code batchUpsert} with a match property named by a non-canonical spelling (such as the column name in upper case) behaves as
 * with the property name: existing rows are updated, new ones inserted, and the match property is excluded from the merge.
 */
class BatchUpsertMatchPropSpellingTest extends TestBase {
    private JdbcDataSource ds;
    private Connection keeper;

    @BeforeEach
    void openDatabase() throws SQLException {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:batch_upsert_spelling_" + UUID.randomUUID());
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

    @Table("spelling_user")
    public static class SpellingUser {
        @Id
        private Long id;
        private String email;
        private String name;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public String getEmail() {
            return email;
        }

        public void setEmail(final String email) {
            this.email = email;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    public interface SpellingUserDao extends CrudDao<SpellingUser, Long, SpellingUserDao> {
    }

    public interface UncheckedSpellingUserDao extends UncheckedCrudDao<SpellingUser, Long, UncheckedSpellingUserDao> {
    }

    private CrudDao<SpellingUser, Long, ?> dao(final boolean unchecked) {
        return unchecked ? JdbcUtil.createDao(UncheckedSpellingUserDao.class, ds) : JdbcUtil.createDao(SpellingUserDao.class, ds);
    }

    private static SpellingUser user(final Long id, final String email, final String name) {
        final SpellingUser user = new SpellingUser();
        user.setId(id);
        user.setEmail(email);
        user.setName(name);
        return user;
    }

    private static List<String> rows(final List<? extends SpellingUser> users) {
        return users.stream().map(it -> it.getId() + "/" + it.getEmail() + "/" + it.getName()).toList();
    }

    // Both spellings, a single entity (no transaction of its own) and several (in a transaction), checked and unchecked.
    @ParameterizedTest
    @CsvSource({ "email,false,false", "EMAIL,false,false", "Email,true,false", "email,false,true", "EMAIL,false,true", "EMAIL,true,true" })
    void batchUpsertKeepsTheLoadedValueOfAMatchPropertyNamedByAnySpelling(final String matchPropName, final boolean unchecked, final boolean several)
            throws SQLException {
        execute("CREATE TABLE spelling_user(id BIGINT PRIMARY KEY, email VARCHAR UNIQUE, name VARCHAR)");
        execute("INSERT INTO spelling_user VALUES(1,'a@x.com','old-a'),(2,'b@x.com','old-b')");
        final CrudDao<SpellingUser, Long, ?> dao = dao(unchecked);

        final List<SpellingUser> entities = several ? List.of(user(null, "a@x.com", "new-a"), user(3L, "c@x.com", "new-c"))
                : List.of(user(null, "a@x.com", "new-a"));

        final List<SpellingUser> result = dao.batchUpsert(entities, List.of(matchPropName), 1);

        // The returned element of the updated entity is the loaded row.
        assertEquals(1L, result.get(0).getId());
        assertEquals("new-a", result.get(0).getName());
        assertEquals(several ? List.of("1/a@x.com/new-a", "3/c@x.com/new-c", "2/b@x.com/old-b") : List.of("1/a@x.com/new-a", "2/b@x.com/old-b"),
                rows(dao.list(Filters.expr("1 = 1 ORDER BY name"))));
    }

    // Beans.mergeInto resolves the ignored names leniently, and batchUpsert passes the resolved ones: either spelling excludes
    // the match property from the merge, while a property that is not excluded is copied.
    @Test
    void mergeExclusionAcceptsEitherSpelling() {
        for (final String spelling : List.of("EMAIL", "email", "Email")) {
            final SpellingUser loaded = user(1L, "a@x.com", "old");

            Beans.mergeInto(user(null, "z@x.com", "new"), loaded, false, DaoUtil.mergeIgnoredPropNames(SpellingUser.class, List.of("id"), List.of(spelling)));
            assertEquals("a@x.com", loaded.getEmail(), spelling);
            assertEquals("new", loaded.getName());
            assertEquals(1L, loaded.getId());
        }

        final SpellingUser loaded = user(1L, "a@x.com", "old");
        Beans.mergeInto(user(null, "z@x.com", "new"), loaded, false, DaoUtil.mergeIgnoredPropNames(SpellingUser.class, List.of("id"), null));
        assertEquals("z@x.com", loaded.getEmail());
    }

    @Table("nullable_spelling_user")
    public static class NullableIdUser extends SpellingUser {
    }

    public interface NullableIdUserDao extends CrudDao<NullableIdUser, Long, NullableIdUserDao> {
    }

    // A row with a NULL id is updated by its match properties, which keep the loaded value and address only that row.
    @ParameterizedTest
    @CsvSource({ "email", "EMAIL" })
    void batchUpsertOfANullIdRowKeepsTheLoadedMatchValue(final String matchPropName) throws SQLException {
        execute("CREATE TABLE nullable_spelling_user(id BIGINT, email VARCHAR UNIQUE, name VARCHAR)");
        execute("INSERT INTO nullable_spelling_user VALUES(NULL,'a@x.com','old-a'),(NULL,'b@x.com','old-b')");
        final NullableIdUserDao dao = JdbcUtil.createDao(NullableIdUserDao.class, ds);
        final NullableIdUser entity = new NullableIdUser();
        entity.setEmail("a@x.com");
        entity.setName("new-a");

        final List<NullableIdUser> result = dao.batchUpsert(List.of(entity), List.of(matchPropName));

        assertEquals("new-a", result.get(0).getName());
        assertEquals(List.of("null/a@x.com/new-a", "null/b@x.com/old-b"), rows(dao.list(Filters.expr("1 = 1 ORDER BY name"))));
    }
}
