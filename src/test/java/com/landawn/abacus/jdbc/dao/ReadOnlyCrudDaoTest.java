package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

public class ReadOnlyCrudDaoTest extends TestBase {

    @Test
    public void testIsInterface() {
        assertTrue(ReadOnlyCrudDao.class.isInterface());
    }

    @Test
    public void testExtendsReadOnlyDao() {
        assertTrue(ReadOnlyDao.class.isAssignableFrom(ReadOnlyCrudDao.class));
    }

    @Test
    public void testExtendsCrudReadOps() {
        assertTrue(CrudReadOps.class.isAssignableFrom(ReadOnlyCrudDao.class));
    }

    @Test
    public void testTypeParameterCount() {
        assertEquals(3, ReadOnlyCrudDao.class.getTypeParameters().length);
    }
}
