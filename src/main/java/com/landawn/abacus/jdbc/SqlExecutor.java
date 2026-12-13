/*
 * Copyright (C) 2015 HaiYang Li
 *
 * Licensed under the Apache License, Version 2.0 (the "License"); you may not use this file except
 * in compliance with the License. You may obtain a copy of the License at
 *
 * https://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software distributed under the License
 * is distributed on an "AS IS" BASIS, WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express
 * or implied. See the License for the specific language governing permissions and limitations under
 * the License.
 */

package com.landawn.abacus.jdbc;

/**
 * Retained as a package-private marker for the former SQL executor. The original implementation
 * is available in version control.
 *
 * @deprecated Use {@link PreparedQuery} for positional parameters, {@link NamedQuery} for named
 *             parameters, {@link CallableQuery} for procedures, or {@link com.landawn.abacus.jdbc.dao.Dao}
 *             for annotation-driven data access. See {@link JdbcUtil} for factory methods.
 */
@Deprecated
final class SqlExecutor {
    /**
     * Private no-arg constructor that prevents instantiation of this archived class.
     */
    private SqlExecutor() {
        throw new AssertionError("No SqlExecutor instances for you!");
    }
}
