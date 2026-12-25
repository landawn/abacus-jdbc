package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

public class NonUpdateCrudDaoTest extends TestBase {

    @Test
    public void testIsInterface() {
        assertTrue(NonUpdateCrudDao.class.isInterface());
    }

    @Test
    public void testExtendsNonUpdateDao() {
        assertTrue(NonUpdateDao.class.isAssignableFrom(NonUpdateCrudDao.class));
    }

    @Test
    public void testExtendsCrudReadOps() {
        assertTrue(CrudReadOps.class.isAssignableFrom(NonUpdateCrudDao.class));
    }

    @Test
    public void testTypeParameterCount() {
        assertEquals(3, NonUpdateCrudDao.class.getTypeParameters().length);
    }
}
