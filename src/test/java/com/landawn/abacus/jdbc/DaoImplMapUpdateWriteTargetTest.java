package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.List;
import java.util.Map;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.annotation.Transient;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.jdbc.dao.UncheckedCrudDao;
import com.landawn.abacus.query.Filters;

/**
 * {@code update(Map, cond)}, {@code update(Map, id)} and {@code update(propName, value, cond)} reject a key naming a
 * {@code @Transient} or {@code @JoinedBy} property up front, as {@code update(entity, propNamesToUpdate)} does, instead of
 * writing the property's naming-policy column (or failing in the database when there is none).
 */
@Tag("integration")
class DaoImplMapUpdateWriteTargetTest extends TestBase {

    @Table("mw_item")
    public static class MwItem {
        @Id
        private long id;
        private String firstName;
        @Transient
        private String scratch;
        @Column("lbl")
        private String label;
        @JoinedBy("id=itemId")
        private List<MwPart> parts;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public String getFirstName() {
            return firstName;
        }

        public void setFirstName(final String firstName) {
            this.firstName = firstName;
        }

        public String getScratch() {
            return scratch;
        }

        public void setScratch(final String scratch) {
            this.scratch = scratch;
        }

        public String getLabel() {
            return label;
        }

        public void setLabel(final String label) {
            this.label = label;
        }

        public List<MwPart> getParts() {
            return parts;
        }

        public void setParts(final List<MwPart> parts) {
            this.parts = parts;
        }
    }

    @Table("mw_part")
    public static class MwPart {
        @Id
        private long id;
        private long itemId;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public long getItemId() {
            return itemId;
        }

        public void setItemId(final long itemId) {
            this.itemId = itemId;
        }
    }

    public interface MwItemDao extends CrudDao<MwItem, Long, MwItemDao> {
    }

    public interface UncheckedMwItemDao extends UncheckedCrudDao<MwItem, Long, UncheckedMwItemDao> {
    }

    private JdbcDataSource ds;

    @BeforeEach
    void setUp() throws SQLException {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:map_update_write_target_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            // The table has columns named like the unmapped properties: without the check, the Map update wrote them.
            st.execute("CREATE TABLE mw_item (id BIGINT PRIMARY KEY, first_name VARCHAR(50), lbl VARCHAR(50), scratch VARCHAR(50),"
                    + " parts VARCHAR(50), extra_col VARCHAR(50))");
            st.execute("INSERT INTO mw_item (id, first_name, lbl, scratch, parts, extra_col) VALUES (1, 'f', 'l', 's', 'p', 'e')");
        }
    }

    @AfterEach
    void tearDown() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("SHUTDOWN");
        }
    }

    private String column(final String name) throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT " + name + " FROM mw_item WHERE id = 1")) {
            assertTrue(rs.next());
            return rs.getString(1);
        }
    }

    @Test
    void updateMap_rejectsTransientAndJoinedByProperties() throws SQLException {
        final MwItemDao dao = JdbcUtil.createDao(MwItemDao.class, ds);

        assertThrows(IllegalArgumentException.class, () -> dao.update(Map.of("scratch", "x"), Filters.eq("id", 1L)));
        assertThrows(IllegalArgumentException.class, () -> dao.update(Map.of("scratch", "x"), 1L));
        assertThrows(IllegalArgumentException.class, () -> dao.update("scratch", "x", Filters.eq("id", 1L)));
        assertThrows(IllegalArgumentException.class, () -> dao.update(Map.of("parts", "x"), 1L));
        // A spelling variant resolves to the same unmapped property.
        assertThrows(IllegalArgumentException.class, () -> dao.update(Map.of("SCRATCH", "x"), 1L));

        assertEquals("s", column("scratch"));
        assertEquals("p", column("parts"));

        // As update(entity, propNamesToUpdate) does.
        final MwItem item = dao.get(1L).orElseThrow();
        assertThrows(IllegalArgumentException.class, () -> dao.update(item, List.of("scratch")));
    }

    @Test
    void uncheckedUpdateMap_rejectsTransientProperty() throws SQLException {
        final UncheckedMwItemDao dao = JdbcUtil.createDao(UncheckedMwItemDao.class, ds);

        assertThrows(IllegalArgumentException.class, () -> dao.update(Map.of("scratch", "x"), Filters.eq("id", 1L)));
        assertThrows(IllegalArgumentException.class, () -> dao.update(Map.of("scratch", "x"), 1L));
        assertEquals("s", column("scratch"));
    }

    @Test
    void updateMap_stillWritesMappedPropertiesAndUnknownColumns() throws SQLException {
        final MwItemDao dao = JdbcUtil.createDao(MwItemDao.class, ds);

        assertEquals(1, dao.update(Map.of("firstName", "f2", "label", "l2"), 1L));
        // A column the entity does not declare is passed through as a column name.
        assertEquals(1, dao.update(Map.of("extra_col", "e2"), Filters.eq("id", 1L)));

        assertEquals("f2", column("first_name"));
        assertEquals("l2", column("lbl"));
        assertEquals("e2", column("extra_col"));
    }
}
