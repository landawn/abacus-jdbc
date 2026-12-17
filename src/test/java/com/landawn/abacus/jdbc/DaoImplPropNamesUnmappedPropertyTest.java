package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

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

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.JoinedBy;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.annotation.Transient;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.query.Filters;

/**
 * Pins what the {@code propNamesToSave}/{@code propNamesToInsert}/{@code propNamesToUpdate} Javadoc of the DAO capability
 * interfaces states: a name of a property that is not a mapped column ({@code @Transient}, {@code @JoinedBy}) is rejected
 * with {@link IllegalArgumentException} before any statement runs, also by the batch overloads with no entity.
 */
@Tag("integration")
class DaoImplPropNamesUnmappedPropertyTest extends TestBase {

    @Table("pu_item")
    public static class PuItem {
        @Id
        private long id;
        private String firstName;
        @Transient
        private String scratch;
        @JoinedBy("id=itemId")
        private List<PuPart> parts;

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

        public List<PuPart> getParts() {
            return parts;
        }

        public void setParts(final List<PuPart> parts) {
            this.parts = parts;
        }
    }

    @Table("pu_part")
    public static class PuPart {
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

    public interface PuItemDao extends CrudDao<PuItem, Long, PuItemDao> {
    }

    private JdbcDataSource ds;

    @BeforeEach
    void setUp() throws SQLException {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:prop_names_unmapped_" + System.nanoTime() + ";DB_CLOSE_DELAY=-1");

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            // Physical columns named like the unmapped properties: a write to them must still be refused.
            st.execute("CREATE TABLE pu_item (id BIGINT PRIMARY KEY, first_name VARCHAR(50), scratch VARCHAR(50), parts VARCHAR(50))");
            st.execute("INSERT INTO pu_item (id, first_name, scratch, parts) VALUES (1, 'f', 's', 'p')");
        }
    }

    @AfterEach
    void tearDown() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("SHUTDOWN");
        }
    }

    private long rowCount() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM pu_item")) {
            assertTrue(rs.next());
            return rs.getLong(1);
        }
    }

    @Test
    void writesNamingUnmappedPropertiesAreRejected() throws SQLException {
        final PuItemDao dao = JdbcUtil.createDao(PuItemDao.class, ds);
        final PuItem item = new PuItem();
        item.setId(2L);
        item.setFirstName("n");
        item.setScratch("x");

        assertThrows(IllegalArgumentException.class, () -> dao.save(item, List.of("id", "scratch")));
        assertThrows(IllegalArgumentException.class, () -> dao.insert(item, List.of("id", "parts")));
        assertThrows(IllegalArgumentException.class, () -> dao.batchSave(List.of(item), List.of("id", "scratch")));
        assertThrows(IllegalArgumentException.class, () -> dao.batchInsert(List.of(item), List.of("id", "scratch")));
        assertEquals(1, rowCount());

        final PuItem stored = dao.get(1L).orElseThrow();
        assertThrows(IllegalArgumentException.class, () -> dao.update(stored, List.of("scratch")));
        assertThrows(IllegalArgumentException.class, () -> dao.update(stored, List.of("parts"), Filters.eq("id", 1L)));
        assertThrows(IllegalArgumentException.class, () -> dao.batchUpdate(List.of(stored), List.of("scratch")));
    }

    @Test
    void batchOverloadsRejectUnmappedPropertyWithoutEntities() {
        final PuItemDao dao = JdbcUtil.createDao(PuItemDao.class, ds);

        assertThrows(IllegalArgumentException.class, () -> dao.batchSave(List.of(), List.of("scratch")));
        assertThrows(IllegalArgumentException.class, () -> dao.batchInsert(List.of(), List.of("parts")));
        assertThrows(IllegalArgumentException.class, () -> dao.batchUpdate(List.of(), List.of("scratch")));
    }
}
