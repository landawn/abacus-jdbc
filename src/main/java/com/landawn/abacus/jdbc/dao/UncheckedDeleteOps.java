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

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.query.condition.Condition;

/**
 * Unchecked-exception delete capability: the {@link DeleteOps} operations re-declared to throw
 * {@link UncheckedSQLException}.
 * 
 * @param <T> the entity type managed by this DAO
 * @param <TD> the self-referencing DAO type
 * @see DeleteOps
 * @see UncheckedDao
 */
@SuppressWarnings("RedundantThrows")
@Beta
sealed interface UncheckedDeleteOps<T, TD extends UncheckedDaoBase<T, TD>> extends DeleteOps<T, TD>, UncheckedDaoBase<T, TD>
        permits UncheckedDao, UncheckedCrudDeleteOps {
    /**
     * Deletes all records matching the specified condition.
     *
     * @param cond the condition to match records for deletion
     * @return the number of records deleted, or {@code 0} if none match
     * @throws IllegalArgumentException if {@code cond} is {@code null} or the DAO cannot resolve a literal or comment boundary
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection, preparing, binding, or executing the statement
     * @see <a href="Dao.html#delete(com.landawn.abacus.query.condition.Condition)">Example for Dao.delete</a>
     */
    @Override
    int delete(final Condition cond) throws IllegalArgumentException, UncheckedSQLException;

}
