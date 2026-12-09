package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.CacheSerialization;
import com.landawn.abacus.jdbc.dao.UncheckedNonUpdateCrudDao;

/**
 * A record that declares accessor-like methods besides its components ({@code getFullName()}, {@code isActive()}) is created
 * by abacus-common from its canonical constructor as of abacus-common 8.3.5; before, such a method counted as a constructor
 * argument and every read failed with "No all arguments constructor found". Pins that abacus-jdbc maps rows to such a record,
 * ignores a selected column named after an extra accessor, and copies such a record in a JSON DAO result cache.
 */
@TestInstance(Lifecycle.PER_CLASS)
public class JdbcRecordExtraAccessorMappingTest extends TestBase {

    public record Person(Long id, String firstName) {
        public String getFullName() {
            return firstName + "!";
        }

        public boolean isActive() {
            return true;
        }

        public String display() {
            return firstName;
        }
    }

    @Table("rec_person")
    public static class PersonRow {
        @Id
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    static final Map<String, Object> SOURCE = new ConcurrentHashMap<>();

    @SuppressWarnings("unchecked")
    public interface PersonCacheDao extends UncheckedNonUpdateCrudDao<PersonRow, Long, PersonCacheDao> {
        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Person getCachedPerson(final String key) {
            return (Person) SOURCE.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default List<Person> getCachedPersons(final String key) {
            return (List<Person>) SOURCE.get(key);
        }

        @CacheResult(enabled = true, serialization = CacheSerialization.JSON)
        default Object getCachedObject(final String key) {
            return SOURCE.get(key);
        }
    }

    private static final String SELECT_COMPONENTS = "SELECT id, first_name FROM rec_person ORDER BY id";

    /** Also selects columns named after the extra accessors {@code getFullName()} and {@code isActive()}. */
    private static final String SELECT_WITH_ACCESSOR_COLUMNS = "SELECT id, first_name, 'zz' AS full_name, FALSE AS active FROM rec_person ORDER BY id";

    private static final List<Person> PERSONS = Arrays.asList(new Person(1L, "a"), new Person(2L, null));

    private JdbcDataSource ds;

    @BeforeAll
    void initDb() throws SQLException {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:jdbc_record_extra_accessor_mapping;DB_CLOSE_DELAY=-1");

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE rec_person (id BIGINT PRIMARY KEY, first_name VARCHAR(16))");
            st.execute("INSERT INTO rec_person VALUES (1, 'a'), (2, NULL)");
        }
    }

    @AfterAll
    void shutdownDb() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("SHUTDOWN");
        }
    }

    @Test
    void listMapsRowsToTheRecord() throws SQLException {
        assertEquals(PERSONS, JdbcUtil.prepareQuery(ds, SELECT_COMPONENTS).list(Person.class));
        // Components are matched by name, not by position.
        assertEquals(PERSONS, JdbcUtil.prepareQuery(ds, "SELECT first_name, id FROM rec_person ORDER BY id").list(Person.class));
        // A component that is not selected is left null.
        assertEquals(Arrays.asList(new Person(1L, null), new Person(2L, null)),
                JdbcUtil.prepareQuery(ds, "SELECT id FROM rec_person ORDER BY id").list(Person.class));
    }

    @Test
    void findFirstAndStreamMapRowsToTheRecord() throws SQLException {
        assertEquals(new Person(1L, "a"), JdbcUtil.prepareQuery(ds, SELECT_COMPONENTS).findFirst(Person.class).orElseThrow());
        assertFalse(JdbcUtil.prepareQuery(ds, "SELECT id, first_name FROM rec_person WHERE id = -1").findFirst(Person.class).isPresent());
        assertEquals(PERSONS, JdbcUtil.prepareQuery(ds, SELECT_COMPONENTS).stream(Person.class).toList());
    }

    @Test
    void biRowMapperMapsRowsToTheRecord() throws SQLException {
        assertEquals(PERSONS, JdbcUtil.prepareQuery(ds, SELECT_COMPONENTS).list(Jdbc.BiRowMapper.to(Person.class)));
        assertEquals(new Person(1L, "a"), JdbcUtil.prepareQuery(ds, SELECT_COMPONENTS).findFirst(Jdbc.BiRowMapper.to(Person.class)).orElseThrow());
        assertEquals(PERSONS, JdbcUtil.prepareQuery(ds, SELECT_COMPONENTS).list(Jdbc.BiRowMapper.to(Person.class, true)));
    }

    // The extra accessors are still listed as properties of the record, so their columns are matched; the values have nowhere
    // to go and the accessors keep computing their results.
    @Test
    void columnNamedAfterAnExtraAccessorIsIgnored() throws SQLException {
        final List<Person> persons = JdbcUtil.prepareQuery(ds, SELECT_WITH_ACCESSOR_COLUMNS).list(Person.class);

        assertEquals(PERSONS, persons);
        assertEquals("a!", persons.get(0).getFullName());
        assertTrue(persons.get(0).isActive());

        assertEquals(new Person(1L, "a"), JdbcUtil.prepareQuery(ds, SELECT_WITH_ACCESSOR_COLUMNS).findFirst(Person.class).orElseThrow());
        assertEquals(PERSONS, JdbcUtil.prepareQuery(ds, SELECT_WITH_ACCESSOR_COLUMNS).list(Jdbc.BiRowMapper.to(Person.class)));
    }

    @Test
    void columnMatchingNeitherComponentNorAccessorIsStillRejected() {
        final String sql = "SELECT id, first_name, 'x' AS display, 'y' AS nickname FROM rec_person ORDER BY id";

        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.prepareQuery(ds, sql).list(Person.class));
        assertThrows(IllegalArgumentException.class, () -> JdbcUtil.prepareQuery(ds, sql).list(Jdbc.BiRowMapper.to(Person.class)));
    }

    @Test
    void jsonDaoCacheCopiesTheRecord() {
        final PersonCacheDao dao = JdbcUtil.createDao(PersonCacheDao.class, ds);
        final Person person = new Person(7L, "g");
        final List<Person> persons = new ArrayList<>(PERSONS);
        SOURCE.put("person", person);
        SOURCE.put("persons", persons);

        // The first call returns the source itself and caches a copy of it; later calls are served copies.
        assertSame(person, dao.getCachedPerson("person"));
        assertEquals(person, dao.getCachedPerson("person"));
        assertNotSame(person, dao.getCachedPerson("person"));

        assertSame(persons, dao.getCachedPersons("persons"));
        final List<Person> copy = dao.getCachedPersons("persons");
        assertNotSame(persons, copy);
        assertEquals(persons, copy);
        assertSame(Person.class, copy.get(0).getClass());

        assertSame(person, dao.getCachedObject("person"));
        assertEquals(person, dao.getCachedObject("person"));
        assertNotSame(person, dao.getCachedObject("person"));
    }
}
