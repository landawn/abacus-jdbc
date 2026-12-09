package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.MappedByKey;
import com.landawn.abacus.jdbc.annotation.MergedById;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.util.u;

/**
 * Merged lists ({@code Jdbc.ResultExtractor.toMergedList} and DAO methods annotated with {@code @MergedById}) are built by
 * abacus-common's {@code Dataset.toMergedEntities}, which as of abacus-common 8.3.5 finds the id column of a nested entity the
 * way it finds the top-level one: also under its {@code @Column} name. Pins that nested entities selected with such a label
 * ({@code "emps.emp_id"}) are de-duplicated like those selected under the property name ({@code "emps.id"}).
 */
@TestInstance(Lifecycle.PER_CLASS)
public class JdbcMergedListNestedIdColumnTest extends TestBase {

    @Table("ml_dept")
    public static class MlDept {
        @Id
        private Long id;
        private String name;
        private List<MlEmp> emps;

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

        public List<MlEmp> getEmps() {
            return emps;
        }

        public void setEmps(final List<MlEmp> emps) {
            this.emps = emps;
        }
    }

    @Table("ml_emp")
    public static class MlEmp {
        @Id
        @Column("emp_id")
        private Long id;
        private String name;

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

    private static final String JOIN_SELECT = "SELECT d.id, d.name, e.emp_id AS \"";
    private static final String JOIN_FROM = "\", e.name AS \"emps.name\" FROM ml_dept d LEFT JOIN ml_emp e ON e.dept_id = d.id";
    private static final String COLUMN_NAMED_ID_JOIN = JOIN_SELECT + "emps.emp_id" + JOIN_FROM;
    private static final String PROPERTY_NAMED_ID_JOIN = JOIN_SELECT + "emps.id" + JOIN_FROM;

    /** Every joined row twice, the nested id labelled with the nested entity's column name. */
    static final String COLUMN_NAMED_ID_SQL = COLUMN_NAMED_ID_JOIN + " UNION ALL " + COLUMN_NAMED_ID_JOIN + " ORDER BY 1, 3";

    /** Every joined row twice, the nested id labelled with the nested entity's property name. */
    static final String PROPERTY_NAMED_ID_SQL = PROPERTY_NAMED_ID_JOIN + " UNION ALL " + PROPERTY_NAMED_ID_JOIN + " ORDER BY 1, 3";

    private static String duplicatedJoin(final String nestedIdLabel) {
        final String join = JOIN_SELECT + nestedIdLabel + JOIN_FROM;

        return join + " UNION ALL " + join + " ORDER BY 1, 3";
    }

    public interface MlDeptDao extends CrudDao<MlDept, Long, MlDeptDao> {
        @Query(COLUMN_NAMED_ID_SQL)
        @MergedById
        List<MlDept> listMergedWithColumnNamedNestedId() throws SQLException;

        @Query(PROPERTY_NAMED_ID_SQL)
        @MergedById
        List<MlDept> listMergedWithPropertyNamedNestedId() throws SQLException;

        @Query(COLUMN_NAMED_ID_JOIN + " WHERE d.id = :id UNION ALL " + COLUMN_NAMED_ID_JOIN + " WHERE d.id = :id ORDER BY 1, 3")
        @MergedById("id")
        u.Optional<MlDept> findMergedWithColumnNamedNestedId(@Bind("id") long id) throws SQLException;

        @Query(COLUMN_NAMED_ID_SQL)
        @MappedByKey("id")
        Map<Long, MlDept> mapMergedWithColumnNamedNestedId() throws SQLException;
    }

    private JdbcDataSource ds;

    @BeforeAll
    void initDb() throws SQLException {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:jdbc_merged_list_nested_id_column;DB_CLOSE_DELAY=-1");

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE ml_dept (id BIGINT PRIMARY KEY, name VARCHAR(32))");
            st.execute("CREATE TABLE ml_emp (emp_id BIGINT PRIMARY KEY, name VARCHAR(32), dept_id BIGINT)");
            st.execute("INSERT INTO ml_dept VALUES (1, 'd1'), (2, 'd2'), (3, 'd3')");
            st.execute("INSERT INTO ml_emp VALUES (10, 'e10', 1), (11, 'e11', 1), (12, 'e12', 2)");
        }
    }

    @AfterAll
    void shutdownDb() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("SHUTDOWN");
        }
    }

    private static List<String> describe(final Collection<MlEmp> emps) {
        final List<String> result = new ArrayList<>();

        for (final MlEmp emp : emps) {
            result.add(emp.getId() + ":" + emp.getName());
        }

        return result;
    }

    private static void assertDept(final MlDept dept, final long id, final String name, final String... emps) {
        assertEquals(id, dept.getId());
        assertEquals(name, dept.getName());

        if (emps.length == 0) {
            // A department without employees: the all-null joined row gives no nested entity.
            assertNull(dept.getEmps());
        } else {
            assertEquals(Arrays.asList(emps), describe(dept.getEmps()));
        }
    }

    /** One entry per department and one per employee, although the query returned each joined row twice. */
    private static void assertMergedOnce(final List<MlDept> depts) {
        assertEquals(3, depts.size());
        assertDept(depts.get(0), 1L, "d1", "10:e10", "11:e11");
        assertDept(depts.get(1), 2L, "d2", "12:e12");
        assertDept(depts.get(2), 3L, "d3");
    }

    @Test
    void toMergedListMergesNestedEntitiesWhoseIdIsLabelledWithItsColumnName() throws SQLException {
        assertMergedOnce(JdbcUtil.prepareQuery(ds, COLUMN_NAMED_ID_SQL).query(Jdbc.ResultExtractor.toMergedList(MlDept.class)));
        assertMergedOnce(JdbcUtil.prepareQuery(ds, COLUMN_NAMED_ID_SQL).query(Jdbc.ResultExtractor.toMergedList(MlDept.class, "id")));
        assertMergedOnce(JdbcUtil.prepareQuery(ds, COLUMN_NAMED_ID_SQL).query(Jdbc.ResultExtractor.toMergedList(MlDept.class, Arrays.asList("id"))));
    }

    @Test
    void toMergedListMergesNestedEntitiesWhoseIdIsLabelledWithItsPropertyName() throws SQLException {
        assertMergedOnce(JdbcUtil.prepareQuery(ds, PROPERTY_NAMED_ID_SQL).query(Jdbc.ResultExtractor.toMergedList(MlDept.class)));
        assertMergedOnce(JdbcUtil.prepareQuery(ds, PROPERTY_NAMED_ID_SQL).query(Jdbc.ResultExtractor.toMergedList(MlDept.class, "id")));
        assertMergedOnce(JdbcUtil.prepareQuery(ds, PROPERTY_NAMED_ID_SQL).query(Jdbc.ResultExtractor.toMergedList(MlDept.class, Arrays.asList("id"))));
    }

    @Test
    void toMergedListMergesNestedEntitiesWhoseIdLabelDiffersInCaseOnly() throws SQLException {
        assertMergedOnce(JdbcUtil.prepareQuery(ds, duplicatedJoin("emps.EMP_ID")).query(Jdbc.ResultExtractor.toMergedList(MlDept.class)));
        assertMergedOnce(JdbcUtil.prepareQuery(ds, duplicatedJoin("emps.ID")).query(Jdbc.ResultExtractor.toMergedList(MlDept.class)));
    }

    @Test
    void mergedByIdDaoMethodMergesNestedEntitiesWhoseIdIsLabelledWithItsColumnName() throws SQLException {
        final MlDeptDao dao = JdbcUtil.createDao(MlDeptDao.class, ds);

        assertMergedOnce(dao.listMergedWithColumnNamedNestedId());
        assertMergedOnce(dao.listMergedWithPropertyNamedNestedId());

        assertDept(dao.findMergedWithColumnNamedNestedId(1L).orElseThrow(), 1L, "d1", "10:e10", "11:e11");
        assertDept(dao.findMergedWithColumnNamedNestedId(3L).orElseThrow(), 3L, "d3");
    }

    @Test
    void mappedByKeyDaoMethodMergesNestedEntitiesWhoseIdIsLabelledWithItsColumnName() throws SQLException {
        final MlDeptDao dao = JdbcUtil.createDao(MlDeptDao.class, ds);
        final Map<Long, MlDept> byId = dao.mapMergedWithColumnNamedNestedId();

        assertEquals(3, byId.size());
        assertDept(byId.get(1L), 1L, "d1", "10:e10", "11:e11");
        assertDept(byId.get(2L), 2L, "d2", "12:e12");
        assertDept(byId.get(3L), 3L, "d3");
    }
}
