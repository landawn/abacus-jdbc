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
package com.landawn.abacus.jdbc.annotation;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * Associates a DAO interface with an external SQL mapper resource. The mapped file provides
 * named SQL definitions (each with a unique id) that the DAO methods reference via
 * {@link Query#id() @Query(id = ...)}.
 *
 * <p>The DAO proxy loads the mapper at proxy-build time ({@code DaoImpl} uses
 * {@code SqlMapper.loadFrom(...)} to parse the resource). Resolved entries become the SQL text used
 * by every {@code @Query(id = "...")} on the same DAO.</p>
 *
 * <p>Each entry retains its parsed named parameters and statement attributes. Mapper attributes for
 * timeout, fetch size, and batch size override the corresponding {@link Query} settings; an optional
 * batch-size method argument still takes precedence at invocation time.</p>
 *
 * <p>{@code @SqlSource} declarations on the DAO's super-interfaces are loaded too. Every loaded id must be a valid
 * Java identifier and unique across all {@code @SqlSource} resources and {@link SqlScript} fields of the DAO and the
 * SQL mapper supplied when the DAO is created; otherwise DAO initialization fails with
 * {@code IllegalArgumentException}.</p>
 *
 * <p><b>Usage Examples:</b></p>
 * <pre>{@code
 * @SqlSource("sql/UserDao.xml")
 * public interface UserDao extends CrudDao<User, Long, UserDao> {
 *
 *     @Query(id = "findActiveAdults")              // Reference into the mapper file.
 *     List<User> findActiveAdults(@Bind("minAge") int minAge) throws SQLException;
 *
 *     @Query(id = "softDeleteById")
 *     int softDeleteById(@Bind("id") Long id) throws SQLException;
 * }
 *
 * // sql/UserDao.xml:
 * // <sqlMapper>
 * //   <sql id="findActiveAdults">
 * //     SELECT * FROM users WHERE status = 'ACTIVE' AND age >= :minAge
 * //   </sql>
 * //   <sql id="softDeleteById">
 * //     UPDATE users SET deleted = 1, deleted_at = NOW() WHERE id = :id
 * //   </sql>
 * // </sqlMapper>
 * }</pre>
 *
 * @see Query#id()
 * @see SqlScript
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.TYPE)
public @interface SqlSource {

    /**
     * Specifies the path to the SQL mapper XML file.
     * After surrounding whitespace is trimmed, the location is passed to
     * {@code SqlMapper.loadFrom(...)} at DAO initialization time and should include the file
     * extension. Several locations may be separated by {@code ,} or {@code ;}.
     *
     * <p>Each location is resolved on the file system only: as given (absolute, or relative to the working
     * directory), and otherwise by searching the common configuration directories (such as build-output,
     * resources and {@code config} directories) and then the working directory tree. A class-path resource
     * packaged inside a JAR is not found; a location that resolves to no file fails DAO initialization with
     * {@code IllegalArgumentException}.</p>
     *
     * <p>Example paths:</p>
     * <pre>{@code
     * @SqlSource("sql/UserDao.xml")              // In sql directory
     * @SqlSource("com/example/dao/UserDao.xml")  // Package-based path
     * @SqlSource("mappers/user-queries.xml")     // Custom naming
     * }</pre>
     *
     * @return the mapper location passed to {@code SqlMapper.loadFrom}. An empty value adds no
     *         resource here. Mappers from superinterfaces and DAO creation still apply.
     */
    String value() default "";
}
