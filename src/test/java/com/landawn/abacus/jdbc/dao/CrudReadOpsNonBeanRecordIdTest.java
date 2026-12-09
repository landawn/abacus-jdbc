package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.JdbcUtil;
import com.landawn.abacus.type.TypeFactory;
import com.landawn.abacus.util.Beans;

/**
 * A record registered with {@link Beans#registerNonBeanClass(Class)} and bound by a custom {@code Type} is a scalar single id:
 * {@code batchGet}/{@code count(ids)} accept it like {@code get}/{@code exists} do, while an (unregistered) record or bean id
 * of a single-id entity is still rejected.
 */
public class CrudReadOpsNonBeanRecordIdTest extends TestBase {

    /** Scalar id value type, stored as its string. */
    public record NonBeanRecordKey(String value) {
    }

    /** An unregistered record: a bean class, so not a valid single id. */
    public record BeanRecordKey(String value) {
    }

    @Table("non_bean_record_id_row")
    public static class NonBeanRecordIdRow {
        @Id
        private NonBeanRecordKey id;
        private String name;

        public NonBeanRecordKey getId() {
            return id;
        }

        public void setId(final NonBeanRecordKey id) {
            this.id = id;
        }

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    // The DAO declares a supertype as its ID type: DAO creation reads a declared ID class that is a record as a bean.
    public interface NonBeanRecordIdRowDao extends CrudDao<NonBeanRecordIdRow, Object, NonBeanRecordIdRowDao> {
    }

    public interface UncheckedNonBeanRecordIdRowDao extends UncheckedCrudDao<NonBeanRecordIdRow, Object, UncheckedNonBeanRecordIdRowDao> {
    }

    @BeforeAll
    static void registerNonBeanRecord() {
        Beans.registerNonBeanClass(NonBeanRecordKey.class);
        TypeFactory.registerType(NonBeanRecordKey.class, NonBeanRecordKey::value, NonBeanRecordKey::new);
    }

    @Test
    public void testBatchGetAndCount_AcceptRegisteredNonBeanRecordAsSingleId() throws SQLException {
        assertTrue(Beans.isRecordClass(NonBeanRecordKey.class));
        assertFalse(Beans.isBeanClass(NonBeanRecordKey.class));
        assertTrue(Beans.isBeanClass(BeanRecordKey.class));

        final JdbcDataSource ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:non_bean_record_id_" + UUID.randomUUID() + ";DB_CLOSE_DELAY=-1");
        JdbcUtil.executeUpdate(ds, "CREATE TABLE non_bean_record_id_row (id VARCHAR(32) PRIMARY KEY, name VARCHAR(32))");
        JdbcUtil.executeUpdate(ds, "INSERT INTO non_bean_record_id_row (id, name) VALUES ('a', 'one'), ('b', 'two'), ('c', 'three')");

        final NonBeanRecordIdRowDao dao = JdbcUtil.createDao(NonBeanRecordIdRowDao.class, ds);
        final UncheckedNonBeanRecordIdRowDao uncheckedDao = JdbcUtil.createDao(UncheckedNonBeanRecordIdRowDao.class, ds);
        final List<NonBeanRecordKey> ids = List.of(new NonBeanRecordKey("a"), new NonBeanRecordKey("c"), new NonBeanRecordKey("x"));

        assertEquals("one", dao.getOrNull(new NonBeanRecordKey("a")).getName());
        assertTrue(dao.exists(new NonBeanRecordKey("b")));

        assertEquals(List.of("one", "three"), names(dao.batchGet(ids)));
        assertEquals(2, dao.count(ids));
        assertEquals(List.of("one", "three"), names(uncheckedDao.batchGet(ids)));
        assertEquals(2, uncheckedDao.count(ids));

        final List<BeanRecordKey> beanIds = List.of(new BeanRecordKey("a"));
        assertThrows(IllegalArgumentException.class, () -> dao.batchGet(beanIds));
        assertThrows(IllegalArgumentException.class, () -> dao.count(beanIds));
        assertThrows(IllegalArgumentException.class, () -> uncheckedDao.batchGet(beanIds));
        assertThrows(IllegalArgumentException.class, () -> dao.batchGet(List.of(Map.of("id", "a"))));
    }

    private static List<String> names(final List<NonBeanRecordIdRow> rows) {
        return rows.stream().map(NonBeanRecordIdRow::getName).sorted().toList();
    }
}
