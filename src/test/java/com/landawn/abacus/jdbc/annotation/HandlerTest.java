package com.landawn.abacus.jdbc.annotation;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.ParameterizedType;
import java.lang.reflect.Type;
import java.lang.reflect.WildcardType;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.jdbc.EmptyHandler;
import com.landawn.abacus.jdbc.Jdbc;

public class HandlerTest extends TestBase {

    @Test
    public void testRetentionPolicy() {
        Retention retention = Handler.class.getAnnotation(Retention.class);
        assertNotNull(retention);
        assertEquals(RetentionPolicy.RUNTIME, retention.value());
    }

    @Test
    public void testTarget() {
        Target target = Handler.class.getAnnotation(Target.class);
        assertNotNull(target);
        Set<ElementType> types = new HashSet<>(Arrays.asList(target.value()));
        assertEquals(2, types.size());
        assertTrue(types.contains(ElementType.METHOD));
        assertTrue(types.contains(ElementType.TYPE));
    }

    @Test
    public void testRepeatable() {
        Repeatable repeatable = Handler.class.getAnnotation(Repeatable.class);
        assertNotNull(repeatable);
        assertEquals(Handlers.class, repeatable.value());
    }

    @Test
    public void testDefaultQualifier() throws Exception {
        assertEquals("", Handler.class.getMethod("qualifier").getDefaultValue());
    }

    @Test
    public void testDefaultImpl() throws Exception {
        assertEquals(EmptyHandler.class, Handler.class.getMethod("impl").getDefaultValue());
    }

    @Test
    public void testImplAcceptsArbitraryGenericHandler() {
        Handler annotation = ObjectHandlerAnnotated.class.getAnnotation(Handler.class);
        assertNotNull(annotation);
        assertEquals(ObjectHandler.class, annotation.impl());
    }

    @Test
    public void testImplGenericReturnTypeIsWidenedWildcard() throws Exception {
        Type genericReturnType = Handler.class.getMethod("impl").getGenericReturnType();
        assertTrue(genericReturnType instanceof ParameterizedType);
        ParameterizedType classType = (ParameterizedType) genericReturnType;
        assertEquals(Class.class, classType.getRawType());

        Type classArg = classType.getActualTypeArguments()[0];
        assertTrue(classArg instanceof WildcardType);
        Type handlerUpperBound = ((WildcardType) classArg).getUpperBounds()[0];
        assertTrue(handlerUpperBound instanceof ParameterizedType);

        ParameterizedType handlerType = (ParameterizedType) handlerUpperBound;
        assertEquals(Jdbc.Handler.class, handlerType.getRawType());

        Type handlerTypeArg = handlerType.getActualTypeArguments()[0];
        assertTrue(handlerTypeArg instanceof WildcardType);
        assertEquals(Object.class, ((WildcardType) handlerTypeArg).getUpperBounds()[0]);
    }

    @Test
    public void testBetaAnnotation() throws Exception {
        try (var in = Handler.class.getResourceAsStream(Handler.class.getSimpleName() + ".class")) {
            assertNotNull(in);
            assertTrue(new String(in.readAllBytes(), java.nio.charset.StandardCharsets.ISO_8859_1).contains("Lcom/landawn/abacus/annotation/Beta;"));
        }
    }

    @Test
    public void testDefaultFilter() throws Exception {
        String[] expected = { ".*" };
        assertArrayEquals(expected, (String[]) Handler.class.getMethod("filter").getDefaultValue());
    }

    @Test
    public void testDefaultExternalCallsOnly() throws Exception {
        assertEquals(false, Handler.class.getMethod("externalCallsOnly").getDefaultValue());
    }

    @Test
    public void testIsAnnotation() {
        assertTrue(Handler.class.isAnnotation());
    }

    public static final class ObjectHandler implements Jdbc.Handler<Object> {
    }

    @Handler(impl = ObjectHandler.class)
    private interface ObjectHandlerAnnotated {
    }
}
