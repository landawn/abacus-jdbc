package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

public class UncheckedReadOnlyDaoTest extends TestBase {

    @Test
    public void testIsInterface() {
        assertTrue(UncheckedReadOnlyDao.class.isInterface());
    }

    @Test
    public void testExtendsUncheckedReadOps() {
        assertTrue(UncheckedReadOps.class.isAssignableFrom(UncheckedReadOnlyDao.class));
    }

    @Test
    public void testExtendsReadOnlyDao() {
        assertTrue(ReadOnlyDao.class.isAssignableFrom(UncheckedReadOnlyDao.class));
    }

    @Test
    public void testTypeParameterCount() {
        assertEquals(2, UncheckedReadOnlyDao.class.getTypeParameters().length);
    }
}
