package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Id;

/**
 * A bean row mapper fills a nested {@code Set<Bean>} property from dotted column labels through abacus-common's
 * {@code BeanInfo.setPropValue}, which as of abacus-common 8.3.5 adds the element to the set only after its properties are
 * set. Pins that an element with value-based {@code equals}/{@code hashCode} can be found in the set the mapper built (it used
 * to be stored under the hash of the still empty element).
 */
@TestInstance(Lifecycle.PER_CLASS)
public class JdbcNestedSetPropertyMappingTest extends TestBase {

    /** Value-based equality over all properties, as Lombok's {@code @Data} generates. */
    public static class NsEmp {
        private Long id;
        private String name;

        public NsEmp() {
        }

        NsEmp(final Long id, final String name) {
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

        @Override
        public boolean equals(final Object obj) {
            return obj instanceof NsEmp && Objects.equals(id, ((NsEmp) obj).id) && Objects.equals(name, ((NsEmp) obj).name);
        }

        @Override
        public int hashCode() {
            return Objects.hash(id, name);
        }

        @Override
        public String toString() {
            return "NsEmp{" + id + ", " + name + "}";
        }
    }

    public static class NsDept {
        @Id
        private Long id;
        private Set<NsEmp> emps;
        private LinkedHashSet<NsEmp> orderedEmps;

        public Long getId() {
            return id;
        }

        public void setId(final Long id) {
            this.id = id;
        }

        public Set<NsEmp> getEmps() {
            return emps;
        }

        public void setEmps(final Set<NsEmp> emps) {
            this.emps = emps;
        }

        public LinkedHashSet<NsEmp> getOrderedEmps() {
            return orderedEmps;
        }

        public void setOrderedEmps(final LinkedHashSet<NsEmp> orderedEmps) {
            this.orderedEmps = orderedEmps;
        }
    }

    private static final String JOIN_SQL = "SELECT d.id, e.id AS \"emps.id\", e.name AS \"emps.name\", e.id AS \"orderedEmps.id\","
            + " e.name AS \"orderedEmps.name\" FROM ns_dept d JOIN ns_emp e ON e.dept_id = d.id ORDER BY d.id, e.id";

    private static final String PREFIXED_JOIN_SQL = "SELECT d.id, e.id AS \"e.id\", e.name AS \"e.name\", e.id AS \"o.id\", e.name AS \"o.name\""
            + " FROM ns_dept d JOIN ns_emp e ON e.dept_id = d.id ORDER BY d.id, e.id";

    private JdbcDataSource ds;

    @BeforeAll
    void initDb() throws SQLException {
        ds = new JdbcDataSource();
        ds.setURL("jdbc:h2:mem:jdbc_nested_set_property_mapping;DB_CLOSE_DELAY=-1");

        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("CREATE TABLE ns_dept (id BIGINT PRIMARY KEY)");
            st.execute("CREATE TABLE ns_emp (id BIGINT PRIMARY KEY, name VARCHAR(32), dept_id BIGINT)");
            st.execute("INSERT INTO ns_dept VALUES (1), (2)");
            st.execute("INSERT INTO ns_emp VALUES (10, 'e10', 1), (11, 'e11', 1), (12, 'e12', 2)");
        }
    }

    @AfterAll
    void shutdownDb() throws SQLException {
        try (Connection conn = ds.getConnection();
             Statement st = conn.createStatement()) {
            st.execute("SHUTDOWN");
        }
    }

    private static void assertSingleFindableElement(final Set<NsEmp> emps, final long id, final String name) {
        assertEquals(1, emps.size());

        final NsEmp element = emps.iterator().next();
        assertEquals(id, element.getId());
        assertEquals(name, element.getName());

        // The set finds its own element, and an equal one: it is stored under the hash of its final state.
        assertTrue(emps.contains(element), "contains(its own element) of " + emps);
        assertTrue(emps.contains(new NsEmp(id, name)), "contains(an equal element) of " + emps);
        assertFalse(emps.contains(new NsEmp()), "contains(an empty element) of " + emps);
        assertEquals(Set.of(new NsEmp(id, name)), emps);
        assertTrue(emps.remove(new NsEmp(id, name)));
        assertTrue(emps.isEmpty());
    }

    /** One bean per joined row (no merging), each holding the row's nested element. */
    private static void assertRows(final List<NsDept> depts) {
        assertEquals(3, depts.size());

        final long[] deptIds = { 1L, 1L, 2L };
        final long[] empIds = { 10L, 11L, 12L };

        for (int i = 0; i < 3; i++) {
            final NsDept dept = depts.get(i);

            assertEquals(deptIds[i], dept.getId());
            assertSame(HashSet.class, dept.getEmps().getClass());
            assertSame(LinkedHashSet.class, dept.getOrderedEmps().getClass());
            assertSingleFindableElement(dept.getEmps(), empIds[i], "e" + empIds[i]);
            assertSingleFindableElement(dept.getOrderedEmps(), empIds[i], "e" + empIds[i]);
        }
    }

    @Test
    void listOfBeanClassStoresNestedSetElementUnderItsFinalHash() throws SQLException {
        assertRows(JdbcUtil.prepareQuery(ds, JOIN_SQL).list(NsDept.class));
    }

    @Test
    void biRowMapperStoresNestedSetElementUnderItsFinalHash() throws SQLException {
        assertRows(JdbcUtil.prepareQuery(ds, JOIN_SQL).list(Jdbc.BiRowMapper.to(NsDept.class)));
        assertRows(JdbcUtil.prepareQuery(ds, JOIN_SQL).stream(Jdbc.BiRowMapper.to(NsDept.class, true)).toList());
    }

    @Test
    void prefixMappedBiRowMapperStoresNestedSetElementUnderItsFinalHash() throws SQLException {
        final Map<String, String> prefixAndPropNameMap = Map.of("e", "emps", "o", "orderedEmps");

        assertRows(JdbcUtil.prepareQuery(ds, PREFIXED_JOIN_SQL).list(Jdbc.BiRowMapper.to(NsDept.class, prefixAndPropNameMap)));
    }

    @Test
    void mergedListKeepsNestedSetElementsFindable() throws SQLException {
        final List<NsDept> depts = JdbcUtil.prepareQuery(ds, JOIN_SQL).query(Jdbc.ResultExtractor.toMergedList(NsDept.class));

        assertEquals(2, depts.size());
        assertEquals(1L, depts.get(0).getId());
        assertEquals(Set.of(new NsEmp(10L, "e10"), new NsEmp(11L, "e11")), depts.get(0).getEmps());
        assertTrue(depts.get(0).getEmps().contains(new NsEmp(11L, "e11")));
        assertTrue(depts.get(0).getOrderedEmps().contains(new NsEmp(10L, "e10")));
        assertEquals(2L, depts.get(1).getId());
        assertEquals(Set.of(new NsEmp(12L, "e12")), depts.get(1).getEmps());
    }
}
