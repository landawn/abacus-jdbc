package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Modifier;
import java.util.Arrays;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

public class SqlExecutorTest extends TestBase {

    @Test
    @SuppressWarnings("deprecation")
    public void testArchivedClassIsDeprecatedFinalAndNonInstantiable() throws Exception {
        assertTrue(SqlExecutor.class.isAnnotationPresent(Deprecated.class));
        assertTrue(Modifier.isFinal(SqlExecutor.class.getModifiers()));
        // WHY: a coverage agent (JaCoCo, under the default `mvn test`) adds synthetic members such as `$jacocoInit`/`$jacocoData`.
        assertEquals(0L, Arrays.stream(SqlExecutor.class.getDeclaredMethods()).filter(m -> !m.isSynthetic()).count());
        assertEquals(0L, Arrays.stream(SqlExecutor.class.getDeclaredFields()).filter(f -> !f.isSynthetic()).count());

        final Constructor<?>[] ctors = SqlExecutor.class.getDeclaredConstructors();
        assertEquals(1, ctors.length);
        assertTrue(Modifier.isPrivate(ctors[0].getModifiers()));

        ctors[0].setAccessible(true);
        final InvocationTargetException thrown = assertThrows(InvocationTargetException.class, ctors[0]::newInstance);
        assertTrue(thrown.getCause() instanceof AssertionError);
    }
}
