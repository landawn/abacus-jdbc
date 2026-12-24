package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.sql.Types;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.query.ParsedSql;

/**
 * Bean batches whose later rows are of another class than the first row: a row is accepted if it is an instance of the
 * class declaring every property read (the first property of a nested path), and rejected before any of its values is bound
 * otherwise. Also pins how a {@code null} object value is bound to every occurrence of a name.
 */
class NamedQueryMixedBeanBatchTest extends TestBase {

    public static class Street {
        private String street;

        public String getStreet() {
            return street;
        }

        public void setStreet(final String street) {
            this.street = street;
        }
    }

    public static class Party {
        private Street address;

        public Street getAddress() {
            return address;
        }

        public void setAddress(final Street address) {
            this.address = address;
        }
    }

    public static class Person extends Party {
        private String nick;

        public String getNick() {
            return nick;
        }

        public void setNick(final String nick) {
            this.nick = nick;
        }
    }

    public static class Company extends Party {
    }

    public record Label(String name) {
    }

    private static <T extends Party> T at(final T party, final String street) {
        final Street address = new Street();
        address.setStreet(street);
        party.setAddress(address);
        return party;
    }

    @Test
    void repeatedNestedPath_acceptsSiblingDeclaringTheFirstPropertyOfThePath() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);

        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("UPDATE t SET a = :address.street, b = :address.street"))) {
            query.addBatchParameters(List.of(at(new Person(), "Main"), at(new Company(), "Oak"), at(new Party(), "Elm")));
        }

        for (final String street : List.of("Main", "Oak", "Elm")) {
            verify(stmt).setString(1, street);
            verify(stmt).setString(2, street);
        }
        verify(stmt, times(3)).addBatch();
    }

    @Test
    void siblingMissingOneProperty_isRejectedBeforeBindingTheNestedPathItHas() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("UPDATE t SET a = :address.street, b = :nick"));

        final ClassCastException e = assertThrows(ClassCastException.class,
                () -> query.addBatchParameters(List.of(at(new Person(), "Main"), at(new Company(), "Oak"))));

        assertEquals("Cannot cast " + Company.class.getCanonicalName() + " to " + Person.class.getCanonicalName(), e.getMessage());
        verify(stmt, never()).setString(1, "Oak");
        verify(stmt, times(1)).addBatch();
        verify(stmt).close();
    }

    @Test
    void reservedOnlyPlaceholders_rejectRowOfAnotherClass() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("UPDATE t SET a = :now, b = :sysTime"));

        assertThrows(ClassCastException.class, () -> query.addBatchParameters(List.of(new Person(), new Company())));

        verify(stmt, times(1)).addBatch();
        verify(stmt).close();
    }

    @Test
    void recordBatch_rejectsAnArrayRow() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);
        final NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("UPDATE t SET a = :name"));

        assertThrows(ClassCastException.class, () -> query.addBatchParameters(List.of(new Label("x"), new Object[] { "y" })));

        verify(stmt).setString(1, "x");
        verify(stmt, never()).setString(1, "y");
        verify(stmt).close();
    }

    @Test
    void nullObject_isBoundToEveryOccurrence() throws SQLException {
        final PreparedStatement stmt = mock(PreparedStatement.class);

        try (NamedQuery query = new NamedQuery(stmt, ParsedSql.parse("SELECT 1 FROM t WHERE a = :a OR b = :b OR c = :a"))) {
            query.setObject("a", null);
            verify(stmt).setObject(1, null);
            verify(stmt).setObject(3, null);
            verify(stmt, never()).setObject(2, null);

            query.setObject("a", null, Types.VARCHAR).setObject("b", null, Types.DECIMAL, 2);
            verify(stmt).setNull(1, Types.VARCHAR);
            verify(stmt).setNull(3, Types.VARCHAR);
            verify(stmt).setNull(2, Types.DECIMAL);
        }
    }
}
