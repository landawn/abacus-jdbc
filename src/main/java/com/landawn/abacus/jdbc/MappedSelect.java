/*
 * Copyright (c) 2026, Haiyang Li.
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
package com.landawn.abacus.jdbc;

import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.Function;

import com.landawn.abacus.jdbc.dao.DaoUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.parser.ParserUtil.PropInfo;
import com.landawn.abacus.query.AbstractQueryBuilder.SP;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.SqlBuilder;

/** Renders mapped DAO and join columns with the caller's requested labels, in encounter order. */
final class MappedSelect {
    private MappedSelect() {
    }

    static SqlBuilder column(final Dsl dsl, final BeanInfo bean, final String name) {
        final String canonical = canonicalName(bean, name);
        return canonical == null || canonical.equals(name) ? dsl.select(name) : dsl.select(Map.of(canonical, name));
    }

    /**
     * Applies the table mapping before the query predicates. The normal property and expression path
     * needs no copy. Use explicit aliases only when the SQL builder needs a different property spelling.
     */
    static SP build(final Dsl dsl, final BeanInfo bean, final Collection<String> names, final Function<SqlBuilder, SqlBuilder> from,
            final Function<SqlBuilder, SP> finish) {
        for (final String name : names) {
            final String canonical = canonicalName(bean, name);
            if (canonical != null && !canonical.equals(name)) {
                return withAliases(dsl, bean, names, from, finish);
            }
        }

        return finish.apply(from.apply(dsl.select(names)));
    }

    private static String canonicalName(final BeanInfo bean, final String name) {
        final PropInfo property = DaoUtil.selectedProperty(bean, name);
        return property == null ? null : property.name;
    }

    private static SP withAliases(final Dsl dsl, final BeanInfo bean, final Collection<String> names, final Function<SqlBuilder, SqlBuilder> from,
            final Function<SqlBuilder, SP> finish) {
        // Only canonical names are reliably mapped and qualified. OWNERCODE can otherwise become ownercode,
        // or owner_code can be ambiguous when the junction table exposes a column of the same name.
        final Map<String, String> aliases = LinkedHashMap.newLinkedHashMap(names.size());
        for (final String name : names) {
            final String canonical = canonicalName(bean, name);
            if (canonical == null || aliases.put(canonical, name) != null) {
                return mixed(dsl, bean, names, from, finish);
            }
        }

        return finish.apply(from.apply(dsl.select(aliases)));
    }

    // A map cannot express a raw SQL expression or two labels for one column. Keep the DSL in charge
    // of rendering each item, including quoting and qualification. Bind the predicate only once.
    private static SP mixed(final Dsl dsl, final BeanInfo bean, final Collection<String> names, final Function<SqlBuilder, SqlBuilder> from,
            final Function<SqlBuilder, SP> finish) {
        // The projection and a quoted table name can both contain " FROM ". Measure the common
        // table clause with a literal projection instead of searching the caller's SQL for it.
        final String template = from.apply(dsl.select("1")).build().query();
        final int fromLength = template.length() - template.indexOf(" FROM ");
        final StringBuilder prefix = new StringBuilder();
        final var iterator = names.iterator();
        while (true) {
            final String name = iterator.next();
            final String part = from.apply(column(dsl, bean, name)).build().query();
            if (iterator.hasNext()) {
                prefix.append(part, "SELECT ".length(), part.length() - fromLength).append(", ");
            } else {
                final SP result = finish.apply(from.apply(column(dsl, bean, name)));
                // Criteria can add DISTINCT or another modifier immediately after SELECT. Insert
                // the preceding columns just before the final projection, keeping that modifier first.
                final String sql = result.query();
                final int offset = sql.indexOf(part.substring("SELECT ".length()));
                if (offset < 0) {
                    throw new IllegalStateException("Cannot locate the SELECT projection in: " + sql);
                }
                return new SP(sql.substring(0, offset) + prefix + sql.substring(offset), result.parameters());
            }
        }
    }
}
