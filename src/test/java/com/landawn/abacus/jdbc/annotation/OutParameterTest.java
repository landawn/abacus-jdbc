package com.landawn.abacus.jdbc.annotation;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.annotation.ElementType;
import java.lang.annotation.Repeatable;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;
import java.lang.reflect.Method;
import java.sql.Types;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

public class OutParameterTest extends TestBase {

    @Test
    public void testOutParameter_RetentionPolicy() {
        Retention retention = OutParameter.class.getAnnotation(Retention.class);
        assertNotNull(retention);
        assertEquals(RetentionPolicy.RUNTIME, retention.value());
    }

    @Test
    public void testOutParameter_Target() {
        Target target = OutParameter.class.getAnnotation(Target.class);
        assertNotNull(target);
        ElementType[] elementTypes = target.value();
        assertEquals(1, elementTypes.length);
        assertEquals(ElementType.METHOD, elementTypes[0]);
    }

    @Test
    public void testOutParameter_IsAnnotation() {
        assertTrue(OutParameter.class.isAnnotation());
    }

    @Test
    public void testOutParameter_IsRepeatable() {
        Repeatable repeatable = OutParameter.class.getAnnotation(Repeatable.class);
        assertNotNull(repeatable);
        assertEquals(OutParameters.class, repeatable.value());
    }

    @Test
    public void testOutParameter_NameDefault() throws Exception {
        Method nameMethod = OutParameter.class.getDeclaredMethod("name");
        Object defaultValue = nameMethod.getDefaultValue();
        assertEquals("", defaultValue);
    }

    @Test
    public void testOutParameter_PositionDefault() throws Exception {
        Method positionMethod = OutParameter.class.getDeclaredMethod("position");
        Object defaultValue = positionMethod.getDefaultValue();
        assertEquals(-1, defaultValue);
    }

    @Test
    public void testOutParameter_SqlTypeHasNoDefault() throws Exception {
        Method sqlTypeMethod = OutParameter.class.getDeclaredMethod("sqlType");
        Object defaultValue = sqlTypeMethod.getDefaultValue();
        assertNull(defaultValue, "sqlType should have no default value (it is required)");
    }

    @Test
    public void testOutParameter_SqlTypeReturnType() throws Exception {
        Method sqlTypeMethod = OutParameter.class.getDeclaredMethod("sqlType");
        assertEquals(int.class, sqlTypeMethod.getReturnType());
    }

    @Test
    public void testOutParameter_ScaleDefault() throws Exception {
        Method scaleMethod = OutParameter.class.getDeclaredMethod("scale");
        assertEquals(int.class, scaleMethod.getReturnType());
        assertEquals(-1, scaleMethod.getDefaultValue());
    }

    @Test
    public void testOutParameter_TypeNameDefault() throws Exception {
        Method typeNameMethod = OutParameter.class.getDeclaredMethod("typeName");
        assertEquals(String.class, typeNameMethod.getReturnType());
        assertEquals("", typeNameMethod.getDefaultValue());
    }

    @Test
    public void testOutParameter_ScaleAndTypeNameOnAnnotatedMethod() throws Exception {
        OutParameter decimalParam = SampleProcedures.class.getDeclaredMethod("withScale").getAnnotation(OutParameter.class);
        assertNotNull(decimalParam);
        assertEquals("discount", decimalParam.name());
        assertEquals(-1, decimalParam.position());
        assertEquals(Types.DECIMAL, decimalParam.sqlType());
        assertEquals(2, decimalParam.scale());
        assertEquals("", decimalParam.typeName());

        OutParameter udtParam = SampleProcedures.class.getDeclaredMethod("withTypeName").getAnnotation(OutParameter.class);
        assertNotNull(udtParam);
        assertEquals("", udtParam.name());
        assertEquals(2, udtParam.position());
        assertEquals(Types.STRUCT, udtParam.sqlType());
        assertEquals(-1, udtParam.scale());
        assertEquals("SCHEMA.ADDRESS_TYPE", udtParam.typeName());
    }

    @Test
    public void testOutParameter_DiscoverableViaReflection() {
        assertNotNull(OutParameter.class.getAnnotation(Retention.class));
        assertNotNull(OutParameter.class.getAnnotation(Target.class));
        assertNotNull(OutParameter.class.getAnnotation(Repeatable.class));
    }

    @Test
    public void testOutParameter_ElementCount() {
        Method[] methods = OutParameter.class.getDeclaredMethods();
        assertEquals(5, methods.length, "OutParameter should have exactly 5 elements: name, position, sqlType, scale, typeName");
    }

    private interface SampleProcedures {
        @OutParameter(name = "discount", sqlType = Types.DECIMAL, scale = 2)
        void withScale();

        @OutParameter(position = 2, sqlType = Types.STRUCT, typeName = "SCHEMA.ADDRESS_TYPE")
        void withTypeName();
    }
}
