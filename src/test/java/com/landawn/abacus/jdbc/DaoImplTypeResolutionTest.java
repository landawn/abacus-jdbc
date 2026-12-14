package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.TypeVariable;
import java.util.List;
import java.util.Map;
import java.util.Set;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("base-test")
class DaoImplTypeResolutionTest {
    private static final TypeVariable<?> FIRST = Results.class.getTypeParameters()[0];
    private static final TypeVariable<?> SECOND = Results.class.getTypeParameters()[1];
    private static final TypeVariable<?> THIRD = Results.class.getTypeParameters()[2];

    @Test
    void chainedBindings_resolveTransitivelyAndStopAtUnboundVariables() {
        assertSame(String.class, DaoImpl.resolveBoundTypeDeeply(FIRST, Map.of(FIRST, SECOND, SECOND, THIRD, THIRD, String.class)));
        assertSame(SECOND, DaoImpl.resolveBoundTypeDeeply(FIRST, Map.of(FIRST, SECOND)));
        assertSame(SECOND, DaoImpl.resolveBoundTypeDeeply(FIRST, Map.of(FIRST, SECOND, SECOND, SECOND)));
        assertSame(FIRST, DaoImpl.resolveBoundTypeDeeply(FIRST, Map.of(FIRST, FIRST)));
        assertSame(FIRST, DaoImpl.resolveBoundTypeDeeply(FIRST, Map.of(FIRST, SECOND, SECOND, FIRST)));
    }

    @Test
    void unrelatedBindings_preserveGenericArraysAndDoNotContributeCacheTypes() throws ReflectiveOperationException {
        final Type array = result("array");
        assertSame(array, DaoImpl.resolveBoundTypeDeeply(array, Map.of()));
        assertSame(array, DaoImpl.resolveBoundTypeDeeply(array, Map.of(SECOND, Long.class)));
        assertSame(array, DaoImpl.eraseUninstantiableBoundBeanClasses(array, Set.of(Number.class)));
        assertTrue(DaoImpl.boundTypeVariableClasses(array, Map.of()).isEmpty());
        assertTrue(DaoImpl.boundTypeVariableClasses(array, Map.of(SECOND, Long.class)).isEmpty());
    }

    @Test
    void recursiveBinding_keepsItsUnresolvedTailWithoutInventingAConcreteElementType() throws ReflectiveOperationException {
        final Map<TypeVariable<?>, Type> recursive = Map.of(FIRST, result("list"));
        final Type resolved = DaoImpl.resolveBoundTypeDeeply(FIRST, recursive);
        assertTrue(DaoImpl.boundTypeVariableClasses(FIRST, recursive).isEmpty());
        assertSame(resolved, DaoImpl.eraseUninstantiableBoundBeanClasses(resolved, Set.of(Number.class)));

        Type tail = assertInstanceOf(ParameterizedType.class, resolved);
        while (tail instanceof ParameterizedType list) {
            assertSame(List.class, list.getRawType());
            tail = list.getActualTypeArguments()[0];
        }
        assertSame(FIRST, tail);
    }

    @Test
    void ownerAndMemberBindings_matchTheEquivalentJavaDeclarations() throws ReflectiveOperationException {
        final Map<TypeVariable<?>, Type> bindings = Map.of(FIRST, String.class, SECOND, Long.class);
        assertEquals(Set.of(String.class, Long.class), DaoImpl.boundTypeVariableClasses(result("view"), bindings));
        assertMatchesJava("view", bindings);
        assertMatchesJava("marker", bindings);
        assertMatchesJava("groups", bindings);
    }

    @Test
    void wildcardBounds_distinguishLowerUpperAndUnboundedTypes() throws ReflectiveOperationException {
        final Map<TypeVariable<?>, Type> bindings = Map.of(FIRST, String.class, SECOND, Object.class);
        final Type upper = assertMatchesJava("upper", bindings);
        final Type lower = assertMatchesJava("lower", bindings);
        final Type unbounded = assertMatchesJava("unbounded", bindings);
        assertSame(lower, DaoImpl.eraseUninstantiableBoundBeanClasses(lower, Set.of(String.class)));

        final Type upperArgument = argument(upper);
        assertNotEquals(upperArgument, argument(lower));
        assertNotEquals(upperArgument, argument(unbounded));
        assertNotEquals(upperArgument, String.class);
        assertNotEquals(upper, String.class);
    }

    private static Type argument(final Type list) {
        return ((ParameterizedType) list).getActualTypeArguments()[0];
    }

    private static Type result(final String name) throws ReflectiveOperationException {
        return Results.class.getDeclaredMethod(name).getGenericReturnType();
    }

    private static Type assertMatchesJava(final String name, final Map<TypeVariable<?>, Type> bindings) throws ReflectiveOperationException {
        final Type resolved = DaoImpl.resolveBoundTypeDeeply(result(name), bindings);
        final Type expected = Concrete.class.getDeclaredMethod(name).getGenericReturnType();
        assertEquals(expected, resolved);
        assertEquals(resolved, expected);
        assertEquals(expected.hashCode(), resolved.hashCode());
        assertEquals(expected.getTypeName(), resolved.getTypeName());
        return resolved;
    }

    private static class Scope<T> {
        class View<U> {
        }

        class Marker {
        }
    }

    private interface Results<A, B, C> {
        A[] array();

        List<A> list();

        Scope<A>.View<B> view();

        Scope<A>.Marker marker();

        Map<A, B>[] groups();

        List<? extends A> upper();

        List<? super A> lower();

        List<? extends B> unbounded();
    }

    private interface Concrete {
        Scope<String>.View<Long> view();

        Scope<String>.Marker marker();

        Map<String, Long>[] groups();

        List<? extends String> upper();

        List<? super String> lower();

        List<?> unbounded();
    }
}
