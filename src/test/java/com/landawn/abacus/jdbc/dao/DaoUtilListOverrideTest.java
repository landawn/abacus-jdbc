/*
 * Copyright (C) 2026 HaiYang Li
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except in compliance with the License. You may obtain a copy of the License at
 *
 * http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied. See the License for the specific language governing permissions and limitations under the License.
 */
package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.lang.reflect.Proxy;
import java.sql.SQLException;
import java.util.Collection;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.jdbc.Jdbc;
import com.landawn.abacus.jdbc.annotation.Query;
import com.landawn.abacus.query.condition.Condition;

/** Which {@code list(Collection, Condition)} declarations hand the projection of {@code batchGet} to the application. */
class DaoUtilListOverrideTest extends TestBase {

    public static class Row {
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    interface PlainDao extends CrudDao<Row, Long, PlainDao> {
    }

    interface PlainUncheckedDao extends UncheckedCrudDao<Row, Long, PlainUncheckedDao> {
    }

    interface PlainReadOnlyDao extends ReadOnlyCrudDao<Row, Long, PlainReadOnlyDao> {
    }

    interface RedeclaringDao extends CrudDao<Row, Long, RedeclaringDao> {
        @Override
        List<Row> list(Collection<String> selectPropNames, Condition cond) throws SQLException;
    }

    interface QueryDao extends CrudDao<Row, Long, QueryDao> {
        @Override
        @Query("SELECT id FROM row_table")
        List<Row> list(Collection<String> selectPropNames, Condition cond) throws SQLException;
    }

    interface DefaultBase<TD extends DefaultBase<TD>> extends CrudDao<Row, Long, TD> {
        @Override
        default List<Row> list(final Collection<String> selectPropNames, final Condition cond) throws SQLException {
            return List.of();
        }
    }

    interface InheritingDao extends DefaultBase<InheritingDao> {
    }

    interface RestoringDao extends DefaultBase<RestoringDao> {
        // Declared abstract again: the built-in implementation runs.
        @Override
        List<Row> list(Collection<String> selectPropNames, Condition cond) throws SQLException;
    }

    interface OtherOverloadDao extends CrudDao<Row, Long, OtherOverloadDao> {
        @Override
        default <R> List<R> list(final Condition cond, final Jdbc.RowMapper<? extends R> rowMapper) throws SQLException {
            return List.of();
        }
    }

    private static boolean overrides(final Class<?>... interfaces) {
        final Object proxy = Proxy.newProxyInstance(DaoUtilListOverrideTest.class.getClassLoader(), interfaces, (target, method, args) -> null);
        return DaoUtil.hasApplicationListOverride(proxy);
    }

    @Test
    void onlyAnEffectiveDefaultOrQueryDeclarationIsAnOverride() {
        assertEquals(false, overrides(PlainDao.class));
        assertEquals(false, overrides(PlainUncheckedDao.class));
        assertEquals(false, overrides(PlainReadOnlyDao.class));
        assertEquals(false, overrides(RedeclaringDao.class));
        assertEquals(false, overrides(OtherOverloadDao.class));
        assertEquals(false, overrides(RestoringDao.class));

        assertEquals(true, overrides(QueryDao.class));
        assertEquals(true, overrides(InheritingDao.class));
        assertEquals(true, overrides(Runnable.class, InheritingDao.class));
    }
}
