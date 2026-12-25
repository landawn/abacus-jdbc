package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

public class UncheckedNonUpdateDaoTest extends TestBase {

    @Test
    public void testIsInterface() {
        assertTrue(UncheckedNonUpdateDao.class.isInterface());
    }

    @Test
    public void testExtendsUncheckedReadOps() {
        assertTrue(UncheckedReadOps.class.isAssignableFrom(UncheckedNonUpdateDao.class));
    }

    @Test
    public void testExtendsNonUpdateDao() {
        assertTrue(NonUpdateDao.class.isAssignableFrom(UncheckedNonUpdateDao.class));
    }

    @Test
    public void testTypeParameterCount() {
        assertEquals(2, UncheckedNonUpdateDao.class.getTypeParameters().length);
    }
}
