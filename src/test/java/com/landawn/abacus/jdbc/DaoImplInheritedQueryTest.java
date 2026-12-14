package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.lang.reflect.InvocationTargetException;
import java.sql.SQLException;
import java.util.function.Predicate;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.jdbc.DaoImplReadOperationsTestSupport.Record;
import com.landawn.abacus.jdbc.annotation.Bind;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.jdbc.annotation.SqlFragment;
import com.landawn.abacus.jdbc.dao.Dao;

import net.bytebuddy.ByteBuddy;
import net.bytebuddy.description.annotation.AnnotationDescription;
import net.bytebuddy.description.modifier.SyntheticState;
import net.bytebuddy.description.modifier.Visibility;
import net.bytebuddy.implementation.FixedValue;

class DaoImplInheritedQueryTest extends DaoImplAnnotatedQueryTestSupport {
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void siblingMethods_preferCovariantAndAnnotatedQueriesRegardlessOfDeclarationOrder(final boolean reversed) throws SQLException {
        final General general = reversed ? create(ReverseDao.class) : create(ForwardDao.class);
        final Specific specific = (Specific) general;
        when(rows.next()).thenReturn(true, true, false);
        when(rows.getObject(1)).thenReturn(15L, 27L);

        assertEquals(15L, general.score());
        assertEquals(27L, specific.assigned());
        assertEquals("coverage_record", general.targetTableName());
        assertEquals("overridden", specific.label());
        verify(connection).prepareStatement(startsWith("SELECT score FROM coverage_record"));
        verify(connection).prepareStatement(startsWith("SELECT id FROM coverage_record"));
    }

    @Test
    void jdkDefaultMethods_delegateToTheSpecializedPredicateThroughTheDaoProxy() throws SQLException {
        final PredicateDao dao = create(PredicateDao.class);
        final Predicate<Long> allowed = dao.and(value -> value < 10);

        assertTrue(allowed.test(4L));
        assertFalse(allowed.test(15L));
        assertFalse(allowed.test(-1L));
        assertTrue(dao.negate().test(0L));
        verifyNoInteractions(source, connection, statement);
    }

    @Test
    void generatedDao_usesRetainedParameterNamesForBareFragmentAndBindAnnotations() throws Exception {
        // Supply the same method metadata that javac emits with -parameters, independent of the project's compiler flags.
        final AnnotationDescription query = AnnotationDescription.Builder.ofType(Query.class)
                .defineArray("value", "SELECT id FROM coverage_record WHERE id = :id {ordering}")
                .build();
        final Class<? extends PredicateDao> type = new ByteBuddy().makeInterface(PredicateDao.class)
                .defineMethod("lookup", Long.class, Visibility.PUBLIC)
                .withParameter(String.class, "ordering")
                .annotateParameter(AnnotationDescription.Builder.ofType(SqlFragment.class).build())
                .withParameter(long.class, "id")
                .annotateParameter(AnnotationDescription.Builder.ofType(Bind.class).build())
                .throwing(SQLException.class)
                .withoutCode()
                .annotateMethod(query)
                .make()
                .load(PredicateDao.class.getClassLoader())
                .getLoaded()
                .asSubclass(PredicateDao.class);
        final PredicateDao dao = create(type);
        when(rows.next()).thenReturn(true, false);
        when(rows.getObject(1)).thenReturn(15L);

        assertEquals(15L, type.getMethod("lookup", String.class, long.class).invoke(dao, "ORDER BY id", 15L));
        verify(connection).prepareStatement(startsWith("SELECT id FROM coverage_record WHERE id = ? ORDER BY id"));
        verify(statement).setLong(1, 15L);
    }

    @Test
    void generatedDao_syntheticMethodsRequireExactlyOneCompatibleOverload() throws Exception {
        // Generators can emit synthetic entry points without an erased declaration in a parent interface.
        final Class<? extends PredicateDao> type = new ByteBuddy().makeInterface(PredicateDao.class)
                .defineMethod("describe", String.class, Visibility.PUBLIC)
                .withParameters(String.class)
                .intercept(FixedValue.value("text"))
                .defineMethod("describe", String.class, Visibility.PUBLIC)
                .withParameters(Integer.class)
                .intercept(FixedValue.value("number"))
                .defineMethod("describe", Integer.class, Visibility.PUBLIC)
                .withParameters(StringBuilder.class)
                .intercept(FixedValue.value(1))
                .defineMethod("describe", String.class, Visibility.PUBLIC)
                .intercept(FixedValue.value("empty"))
                .defineMethod("describe", String.class, Visibility.PUBLIC, SyntheticState.SYNTHETIC)
                .withParameters(CharSequence.class)
                .withoutCode()
                .defineMethod("describe", Object.class, Visibility.PUBLIC, SyntheticState.SYNTHETIC)
                .withParameters(Object.class)
                .withoutCode()
                .make()
                .load(PredicateDao.class.getClassLoader())
                .getLoaded()
                .asSubclass(PredicateDao.class);
        final PredicateDao dao = create(type);

        assertEquals("text", type.getMethod("describe", CharSequence.class).invoke(dao, "input"));
        assertEquals("number", type.getMethod("describe", Integer.class).invoke(dao, 123));
        assertEquals(1, type.getMethod("describe", StringBuilder.class).invoke(dao, new StringBuilder("x")));
        assertEquals("empty", type.getMethod("describe").invoke(dao));
        final var ambiguous = type.getMethod("describe", Object.class);
        final InvocationTargetException failure = assertThrows(InvocationTargetException.class, () -> ambiguous.invoke(dao, "input"));
        assertInstanceOf(UnsupportedOperationException.class, failure.getCause());
        assertTrue(failure.getCause().getMessage().contains("describe"));
        verifyNoInteractions(source, connection, statement);
    }

    public interface General {
        @Query("SELECT fallback FROM coverage_record")
        Number score() throws SQLException;

        Long assigned() throws SQLException;

        String targetTableName();

        default String label() {
            return "general";
        }
    }

    public interface Specific {
        @Query("SELECT score FROM coverage_record")
        Long score() throws SQLException;

        @Query("SELECT id FROM coverage_record")
        Long assigned() throws SQLException;

        String label();
    }

    public interface ForwardDao extends Dao<Record, ForwardDao>, General, Specific {
        @Override
        default String label() {
            return "overridden";
        }
    }

    public interface ReverseDao extends Specific, General, Dao<Record, ReverseDao> {
        @Override
        default String label() {
            return "overridden";
        }
    }

    public interface PredicateDao extends Dao<Record, PredicateDao>, Predicate<Long> {
        @Override
        default boolean test(final Long value) {
            return value > 0;
        }
    }
}
