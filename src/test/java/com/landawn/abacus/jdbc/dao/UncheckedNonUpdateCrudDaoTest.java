package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

public class UncheckedNonUpdateCrudDaoTest extends TestBase {

    @Test
    public void testIsInterface() {
        assertTrue(UncheckedNonUpdateCrudDao.class.isInterface());
    }

    @Test
    public void testExtendsUncheckedNonUpdateDao() {
        assertTrue(UncheckedNonUpdateDao.class.isAssignableFrom(UncheckedNonUpdateCrudDao.class));
    }

    @Test
    public void testExtendsNonUpdateCrudDao() {
        assertTrue(NonUpdateCrudDao.class.isAssignableFrom(UncheckedNonUpdateCrudDao.class));
    }

    @Test
    public void testExtendsUncheckedCrudReadOps() {
        assertTrue(UncheckedCrudReadOps.class.isAssignableFrom(UncheckedNonUpdateCrudDao.class));
    }

    @Test
    public void testTypeParameterCount() {
        assertEquals(3, UncheckedNonUpdateCrudDao.class.getTypeParameters().length);
    }
}
