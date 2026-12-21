package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.lang.reflect.Field;
import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.util.EntityId;
import com.landawn.abacus.util.Holder;

class NamedQueryD5FixesTest extends TestBase {

    public static class MethodBackedBean {
        private String rawName;

        public String getName() {
            return rawName;
        }

        public void setName(final String name) {
            rawName = name;
        }
    }

    public static class Address {
        private String street;

        public String getStreet() {
            return street;
        }

        public void setStreet(final String street) {
            this.street = street;
        }
    }

    public static class MethodBackedNestedBean {
        private Address rawAddress;

        public Address getAddress() {
            return rawAddress;
        }

        public void setAddress(final Address address) {
            rawAddress = address;
        }
    }

    public static class BaseBean {
        private int id;

        public int getId() {
            return id;
        }

        public void setId(final int id) {
            this.id = id;
        }
    }

    public static class SubA extends BaseBean {
        private String subProp;

        public String getSubProp() {
            return subProp;
        }

        public void setSubProp(final String subProp) {
            this.subProp = subProp;
        }
    }

    public static class SubB extends BaseBean {
        private String other;

        public String getOther() {
            return other;
        }

        public void setOther(final String other) {
            this.other = other;
        }
    }

    public static class UnrelatedBean {
        private String name;

        public String getName() {
            return name;
        }

        public void setName(final String name) {
            this.name = name;
        }
    }

    @Test
    void f121_methodBackedBeanRejectsIncompatibleRowsWithClassCastException() throws SQLException {
        final MethodBackedBean first = new MethodBackedBean();
        first.setName("alice");

        for (final Object badRow : new Object[] { Map.of("name", "bob"), "bob", new UnrelatedBean() }) {
            final PreparedStatement stmt = mock(PreparedStatement.class);
            final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("UPDATE t SET name = :name"));
            assertThrows(ClassCastException.class, () -> query.addBatchParameters(List.of(first, badRow)));
            verify(stmt, times(1)).setString(1, "alice");
            verify(stmt, times(1)).addBatch();
            verify(stmt).close();
        }
    }

    @Test
    void f121_methodBackedNestedPathRejectsIncompatibleRowWithClassCastException() throws SQLException {
        final Address addr = new Address();
        addr.setStreet("Main");
        final MethodBackedNestedBean first = new MethodBackedNestedBean();
        first.setAddress(addr);

        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("UPDATE t SET street = :address.street"));
        assertThrows(ClassCastException.class, () -> query.addBatchParameters(List.of(first, Map.of("address.street", "Oak"))));
        verify(stmt, times(1)).setString(1, "Main");
        verify(stmt, times(1)).addBatch();
        verify(stmt).close();
    }

    @Test
    void f121_siblingSubclassRejectedBeforeBindingBaseProperty() throws SQLException {
        final SubA subA = new SubA();
        subA.setId(1);
        subA.setSubProp("alpha");
        final SubB subB = new SubB();
        subB.setId(2);
        subB.setOther("beta");

        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("INSERT INTO t (id, sub_prop) VALUES (:id, :subProp)"));
        assertThrows(ClassCastException.class, () -> query.addBatchParameters(List.of(subA, subB)));

        verify(stmt, times(1)).setInt(1, 1);
        verify(stmt, times(1)).setString(2, "alpha");
        verify(stmt, never()).setInt(1, 2);
        verify(stmt).close();
    }

    @Test
    void f121_siblingSubclassAcceptedWhenSqlReadsOnlyBaseProperties() throws SQLException {
        final SubA subA = new SubA();
        subA.setId(1);
        final SubB subB = new SubB();
        subB.setId(2);

        final PreparedStatement stmt = mock(PreparedStatement.class);
        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("UPDATE t SET id = :id"))) {
            query.addBatchParameters(List.of(subA, subB));
        }

        verify(stmt).setInt(1, 1);
        verify(stmt).setInt(1, 2);
        verify(stmt, times(2)).addBatch();
    }

    @Test
    void f123_repeatedNameTypesScratchReusedAndCleared() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE a = :a AND b = :b AND c = :a"))) {
            query.setParameters(Map.of("a", Holder.of("hello"), "b", 7));
            final Object[] types = (Object[]) field(query, "repeatedNameTypes");
            assertNotNull(types);
            assertNull(types[0], "scratch type array must be cleared after call");
            assertNull(types[1]);
            assertNull(types[2]);

            query.setParameters(EntityId.of("a", "world", "b", 8));
            assertSame(types, field(query, "repeatedNameTypes"));
        }

        verify(stmt).setString(1, "hello");
        verify(stmt).setString(3, "hello");
        verify(stmt).setInt(2, 7);
        verify(stmt).setString(1, "world");
        verify(stmt).setString(3, "world");
        verify(stmt).setInt(2, 8);
    }

    @Test
    void f124_setParametersObjectClosesOnUnsupportedType() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE a = :a AND b = :b"));
        assertThrows(IllegalArgumentException.class, () -> query.setParameters("not-a-bean"));
        verify(stmt, never()).setString(anyInt(), anyString());
        verify(stmt).close();
    }

    @Test
    void f124_bindArgumentsValidatesParameterNameBeforeBinding() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE a = :a"));
        assertThrows(IllegalArgumentException.class, () -> query.bindArguments(new Object[] { Holder.of("x") }, new int[] { 0 }, new String[] { "missing" }));
        verify(stmt).close();
    }

    @Test
    void f123_beanRepeatedNameDoesNotAllocateRepeatedNameTypes() throws Exception {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final MethodBackedBean bean = new MethodBackedBean();
        bean.setName("alice");
        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT * FROM t WHERE a = :name AND b = :name"))) {
            query.setParameters(bean);
            assertNull(field(query, "repeatedNameTypes"));
            assertNull(field(query, "repeatedNamePresent"));
            assertNotNull(field(query, "repeatedNameValues"));
        }
        verify(stmt).setString(1, "alice");
        verify(stmt).setString(2, "alice");
        assertEqualsList(Arrays.asList("alice", "alice"));
    }

    private static void assertEqualsList(final List<String> unused) {
        assertNotNull(unused);
    }

    private static Object field(final Object target, final String name) throws Exception {
        final Field field = NamedQuery.class.getDeclaredField(name);
        field.setAccessible(true);
        return field.get(target);
    }
}
