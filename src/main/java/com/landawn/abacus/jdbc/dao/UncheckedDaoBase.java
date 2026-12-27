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
import java.util.Collection;

import com.landawn.abacus.annotation.Beta;
import com.landawn.abacus.exception.UncheckedSQLException;
import com.landawn.abacus.jdbc.NamedQuery;
import com.landawn.abacus.jdbc.PreparedQuery;
import com.landawn.abacus.jdbc.annotation.NonDBOperation;
import com.landawn.abacus.query.ParsedSql;
import com.landawn.abacus.query.condition.Condition;

/**
 * Provides the {@code prepare*} methods of {@link DaoBase} without checked SQL exceptions.
 * A {@link java.sql.SQLException} during connection acquisition, statement preparation or configuration
 * is translated to {@link UncheckedSQLException}, including a SQL cause of a Spring acquisition failure.
 * Other runtime failures, including a Spring connection failure without a SQL cause, propagate unchanged.
 *
 * <p>The returned {@link PreparedQuery} or {@link NamedQuery} retains its own exception contract.
 * Binding parameters and executing the statement can still throw {@link SQLException}.</p>
 *
 * @param <T> the entity type managed by this DAO
 * @param <TD> the self-referencing DAO type
 * @see DaoBase
 * @see UncheckedDao
 * @see UncheckedReadOnlyDao
 * @see UncheckedNonUpdateDao
 */
@SuppressWarnings({ "RedundantThrows", "resource" })
@Beta
public sealed interface UncheckedDaoBase<T, TD extends UncheckedDaoBase<T, TD>> extends DaoBase<T, TD>
        permits UncheckedReadOps, UncheckedInsertOps, UncheckedUpdateOps, UncheckedDeleteOps {

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if {@code sql} is {@code null} or empty
     * @throws UnsupportedOperationException if invoked on a read-only DAO with SQL other than a SELECT that only reads,
     *                                       or on a non-update DAO with SQL other than such a SELECT or an INSERT that only adds rows
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection or preparing or configuring the statement
     */
    @Override
    @Beta
    @NonDBOperation
    default PreparedQuery prepareQuery(final String sql) throws IllegalArgumentException, UnsupportedOperationException, UncheckedSQLException {
        return DaoUtil.uncheckedSql(() -> {
            try {
                return DaoBase.super.prepareQuery(sql);
            } catch (final SQLException e) {
                // Checked parent joins unwrap preparation failures. Connection acquisition failures stay unchecked.
                throw new DaoUtil.StatementPreparationFailure(e);
            }
        });
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if {@code cond} is {@code null}, or the DAO cannot resolve a literal or comment boundary
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection or preparing or configuring the statement
     */
    @Override
    @Beta
    @NonDBOperation
    default PreparedQuery prepareQuery(final Condition cond) throws IllegalArgumentException, UncheckedSQLException {
        return prepareQuery(null, cond);
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if {@code cond} is {@code null}, the DAO cannot resolve a literal or comment boundary,
     *         or {@code selectPropNames} contains a {@code null}, blank or commented expression
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection or preparing or configuring the statement
     */
    @Override
    @Beta
    @NonDBOperation
    PreparedQuery prepareQuery(final Collection<String> selectPropNames, final Condition cond) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if {@code sql} is {@code null} or empty
     * @throws UnsupportedOperationException if invoked on a read-only DAO with SQL other than a SELECT that only reads,
     *                                       or on a non-update DAO with SQL other than such a SELECT or an INSERT that only adds rows
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection or preparing or configuring the statement
     */
    @Override
    @Beta
    @NonDBOperation
    default PreparedQuery prepareQueryForLargeResult(final String sql) throws IllegalArgumentException, UnsupportedOperationException, UncheckedSQLException {
        return DaoUtil.uncheckedSql(() -> DaoBase.super.prepareQueryForLargeResult(sql));
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if {@code cond} is {@code null}, or the DAO cannot resolve a literal or comment boundary
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection or preparing or configuring the statement
     */
    @Override
    @Beta
    @NonDBOperation
    default PreparedQuery prepareQueryForLargeResult(final Condition cond) throws IllegalArgumentException, UncheckedSQLException {
        return prepareQueryForLargeResult(null, cond);
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if {@code cond} is {@code null}, the DAO cannot resolve a literal or comment boundary,
     *         or {@code selectPropNames} contains a {@code null}, blank or commented expression
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection or preparing or configuring the statement
     */
    @Override
    @Beta
    @NonDBOperation
    default PreparedQuery prepareQueryForLargeResult(final Collection<String> selectPropNames, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException {
        return DaoUtil.uncheckedSql(() -> prepareQuery(selectPropNames, cond).configureForLargeResult());
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if {@code namedSql} is {@code null}, empty, or blank,
     *                                  mixes parameter styles, contains a malformed parameter placeholder,
     *                                  or contains positional (unnamed) parameters
     * @throws UnsupportedOperationException if invoked on a read-only DAO with SQL other than a SELECT that only reads,
     *                                       or on a non-update DAO with SQL other than such a SELECT or an INSERT that only adds rows
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection or preparing or configuring the statement
     */
    @Override
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQuery(final String namedSql) throws IllegalArgumentException, UnsupportedOperationException, UncheckedSQLException {
        return DaoUtil.uncheckedSql(() -> DaoBase.super.prepareNamedQuery(namedSql));
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if {@code namedSql} is {@code null},
     *                                  or if {@code namedSql} contains positional (unnamed) parameters
     * @throws UnsupportedOperationException if invoked on a read-only DAO with SQL other than a SELECT that only reads,
     *                                       or on a non-update DAO with SQL other than such a SELECT or an INSERT that only adds rows
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection or preparing or configuring the statement
     */
    @Override
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQuery(final ParsedSql namedSql) throws IllegalArgumentException, UnsupportedOperationException, UncheckedSQLException {
        return DaoUtil.uncheckedSql(() -> DaoBase.super.prepareNamedQuery(namedSql));
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if {@code cond} is {@code null}, the DAO cannot resolve a literal or comment boundary,
     *         or the generated SQL mixes parameter styles, contains a malformed parameter placeholder, or contains positional
     *         (unnamed) parameters
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection or preparing or configuring the statement
     */
    @Override
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQuery(final Condition cond) throws IllegalArgumentException, UncheckedSQLException {
        return prepareNamedQuery(null, cond);
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if {@code cond} is {@code null}, the DAO cannot resolve a literal or comment boundary,
     *         or {@code selectPropNames} contains a {@code null}, blank or commented expression. Also thrown if the generated SQL
     *         mixes parameter styles, contains a malformed placeholder or contains positional (unnamed) parameters
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection or preparing or configuring the statement
     */
    @Override
    @Beta
    @NonDBOperation
    NamedQuery prepareNamedQuery(final Collection<String> selectPropNames, final Condition cond) throws IllegalArgumentException, UncheckedSQLException;

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if {@code namedSql} is {@code null}, empty, or blank,
     *                                  mixes parameter styles, contains a malformed parameter placeholder,
     *                                  or contains positional (unnamed) parameters
     * @throws UnsupportedOperationException if invoked on a read-only DAO with SQL other than a SELECT that only reads,
     *                                       or on a non-update DAO with SQL other than such a SELECT or an INSERT that only adds rows
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection or preparing or configuring the statement
     */
    @Override
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQueryForLargeResult(final String namedSql)
            throws IllegalArgumentException, UnsupportedOperationException, UncheckedSQLException {
        return DaoUtil.uncheckedSql(() -> DaoBase.super.prepareNamedQueryForLargeResult(namedSql));
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if {@code namedSql} is {@code null},
     *                                  or if {@code namedSql} contains positional (unnamed) parameters
     * @throws UnsupportedOperationException if invoked on a read-only DAO with SQL other than a SELECT that only reads,
     *                                       or on a non-update DAO with SQL other than such a SELECT or an INSERT that only adds rows
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection or preparing or configuring the statement
     */
    @Override
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQueryForLargeResult(final ParsedSql namedSql)
            throws IllegalArgumentException, UnsupportedOperationException, UncheckedSQLException {
        return DaoUtil.uncheckedSql(() -> DaoBase.super.prepareNamedQueryForLargeResult(namedSql));
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if {@code cond} is {@code null}, the DAO cannot resolve a literal or comment boundary,
     *         or the generated SQL mixes parameter styles, contains a malformed parameter placeholder, or contains positional
     *         (unnamed) parameters
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection or preparing or configuring the statement
     */
    @Override
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQueryForLargeResult(final Condition cond) throws IllegalArgumentException, UncheckedSQLException {
        return prepareNamedQueryForLargeResult(null, cond);
    }

    /**
     * {@inheritDoc}
     *
     * @throws IllegalArgumentException if {@code cond} is {@code null}, the DAO cannot resolve a literal or comment boundary,
     *         or {@code selectPropNames} contains a {@code null}, blank or commented expression. Also thrown if the generated SQL
     *         mixes parameter styles, contains a malformed placeholder or contains positional (unnamed) parameters
     * @throws UncheckedSQLException if a SQL error occurs while acquiring a connection or preparing or configuring the statement
     */
    @Override
    @Beta
    @NonDBOperation
    default NamedQuery prepareNamedQueryForLargeResult(final Collection<String> selectPropNames, final Condition cond)
            throws IllegalArgumentException, UncheckedSQLException {
        return DaoUtil.uncheckedSql(() -> prepareNamedQuery(selectPropNames, cond).configureForLargeResult());
    }
}
