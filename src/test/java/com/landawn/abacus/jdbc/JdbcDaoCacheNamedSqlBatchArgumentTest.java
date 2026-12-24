package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Collection;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple3;

/** The built-in caches find the entities of a named-SQL batch by the declared parameter types, not by the argument values. */
class JdbcDaoCacheNamedSqlBatchArgumentTest extends TestBase {

    private static Method batchInsert(final Class<?>... parameterTypes) {
        return JdbcUtil.BUILT_IN_DAO_UPDATE_METHODS.stream()
                .filter(it -> it.getName().equals("batchInsert") && Arrays.equals(it.getParameterTypes(), parameterTypes))
                .findFirst()
                .orElseThrow();
    }

    private static boolean isNoRow(final Method method, final Object... args) {
        final Tuple3<Method, ImmutableList<Class<?>>, Class<?>> signature = Tuple.of(method, ImmutableList.copyOf(List.of(method.getParameterTypes())),
                method.getReturnType());
        return Jdbc.isBuiltInUpdateOfNoRow(null, args, signature);
    }

    @Test
    void nullSqlArgumentIsNotAnEmptyBatch() {
        final Method namedSql = batchInsert(String.class, Collection.class);
        final Method plain = batchInsert(Collection.class);

        assertFalse(isNoRow(namedSql, null, List.of("entity")));
        assertTrue(isNoRow(namedSql, null, List.of()));
        assertTrue(isNoRow(namedSql, "INSERT", null));

        assertFalse(isNoRow(plain, List.of("entity")));
        assertTrue(isNoRow(plain, new Object[] { null }));
        assertFalse(isNoRow(plain, (Object[]) null));
    }

    @Test
    void missingCollectionArgumentStillInvalidates() {
        final Method namedSql = batchInsert(String.class, Collection.class);

        assertFalse(isNoRow(namedSql, "INSERT"));
        assertFalse(isNoRow(namedSql));
    }
}
