/*
 * Copyright (c) 2021, Haiyang Li.
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */
package com.landawn.abacus.jdbc.dao;

import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;

import com.landawn.abacus.jdbc.JoinInfo;
import com.landawn.abacus.util.N;

/** Coordinates eager and batched loads without bypassing a DAO's per-class loading overrides. */
final class JoinLoader {
    private JoinLoader() {
    }

    static <T> void load(final JoinEntityReadOps<T, ?> dao, final T parent, final Collection<Class<?>> classes) throws SQLException {
        if (parent == null || N.isEmpty(classes)) {
            return;
        }

        if (classes.size() > 1) {
            checkKeys(dao, List.of(parent), classes);
            // WHY: pin dynamically routed dataSource() once across all per-class join loads after key validation.
            JoinTasks.runPinned(dao, () -> {
                for (final Class<?> type : classes) {
                    dao.loadJoinEntities(parent, type);
                }
            });
            return;
        }

        dao.loadJoinEntities(parent, N.firstOrNullIfEmpty(classes));
    }

    static <T> void loadBatches(final JoinEntityReadOps<T, ?> dao, final List<T> parents, final Collection<Class<?>> classes, final int batchSize)
            throws SQLException {
        if (N.isEmpty(parents) || N.isEmpty(classes)) {
            return;
        }

        // A per-class loader can validate only its own slice. Validate the whole materialized result before
        // the first loader can mutate a parent. A stream supplies only its current batch here.
        if (classes.size() > 1 || parents.size() > batchSize) {
            checkKeys(dao, parents, classes);
            // WHY: pin dynamically routed dataSource() once across multi-class or multi-batch join loads
            // after key validation so every class and batch reads from the same database.
            JoinTasks.runPinned(dao, () -> {
                if (parents.size() <= batchSize) {
                    loadBatch(dao, parents, classes);
                } else {
                    N.runByBatch(parents, batchSize, batch -> loadBatch(dao, batch, classes));
                }
            });
            return;
        }

        loadBatch(dao, parents, classes);
    }

    private static <T> void loadBatch(final JoinEntityReadOps<T, ?> dao, final Collection<T> parents, final Collection<Class<?>> classes) throws SQLException {
        // Each class delegates to its own loader. Share one owner snapshot across them and keep
        // its lifetime bounded by the current batch, even for a large materialized result.
        final Collection<T> owners = classes.size() > 1 ? DaoUtil.snapshotJoinOwners(parents) : parents;
        for (final Class<?> type : classes) {
            dao.loadJoinEntities(owners, type);
        }
    }

    static <T> void loadAllBatches(final JoinEntityReadOps<T, ?> dao, final List<T> parents, final int batchSize) throws SQLException {
        if (N.isEmpty(parents)) {
            return;
        }

        if (parents.size() <= batchSize) {
            dao.loadAllJoinEntities(parents);
        } else {
            checkKeys(dao, parents, null);
            // WHY: pin dynamically routed dataSource() once across multi-batch loads after key validation
            // so all batches read from the same database.
            JoinTasks.runPinned(dao, () -> N.runByBatch(parents, batchSize, dao::loadAllJoinEntities));
        }
    }

    /** A null class selection here means every mapped association. */
    @SuppressWarnings("deprecation")
    private static void checkKeys(final JoinEntityBase<?, ?> dao, final Collection<?> parents, final Collection<Class<?>> classes) {
        final Class<?> daoInterface = dao.targetDaoInterface();
        final Class<?> entityClass = dao.targetEntityClass();
        final String table = dao.targetTableName();

        if (daoInterface == null || entityClass == null || table == null) {
            // Manually implemented helpers can supply their own loaders without generated DAO metadata.
            return;
        }

        final Map<String, JoinInfo> joins = JoinInfo.getEntityJoinInfo(daoInterface, entityClass, table);

        if (classes == null) {
            for (final JoinInfo join : joins.values()) {
                join.checkAllJoinKeys(parents);
            }
        } else {
            // WHY: validate every requested class maps to at least one @JoinedBy property before
            // validating entity join keys so an unmapped later class is not masked by a key failure.
            final List<List<String>> propNameGroups = new ArrayList<>(classes.size());

            for (final Class<?> type : classes) {
                final List<String> names = JoinInfo.getJoinEntityPropNamesByType(daoInterface, entityClass, table, type);
                N.checkArgument(!names.isEmpty(), "No joined property of type {} found in class {}", type, entityClass);
                propNameGroups.add(names);
            }

            for (final List<String> names : propNameGroups) {
                for (final String name : names) {
                    joins.get(name).checkAllJoinKeys(parents);
                }
            }
        }
    }
}
