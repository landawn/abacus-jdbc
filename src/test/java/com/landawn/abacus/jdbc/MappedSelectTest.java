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

import static com.landawn.abacus.query.Dsl.PSC;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.util.ImmutableList;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.query.AbstractQueryBuilder.SP;
import com.landawn.abacus.query.SqlBuilder;

@Tag("base-test")
class MappedSelectTest {

    public static class SampleItem {
        private long id;

        @Column("owner_code")
        private String ownerCode;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }

        public String getOwnerCode() {
            return ownerCode;
        }

        public void setOwnerCode(final String ownerCode) {
            this.ownerCode = ownerCode;
        }
    }

    private static final BeanInfo ITEM_BEAN = ParserUtil.getBeanInfo(SampleItem.class);

    @Test
    void fastPathAndAliasPathInvokeFromAndFinishOnce() {
        final AtomicInteger fastFromCalls = new AtomicInteger();
        final AtomicInteger fastFinishCalls = new AtomicInteger();
        final SP fast = MappedSelect.build(PSC, ITEM_BEAN, List.of("id", "ownerCode"), sb -> {
            fastFromCalls.incrementAndGet();
            return sb.from("items", SampleItem.class);
        }, sb -> {
            fastFinishCalls.incrementAndGet();
            return sb.build();
        });
        assertEquals(1, fastFromCalls.get());
        assertEquals(1, fastFinishCalls.get());
        assertTrue(fast.query().contains("owner_code"), fast.query());

        final AtomicInteger aliasFromCalls = new AtomicInteger();
        final AtomicInteger aliasFinishCalls = new AtomicInteger();
        final SP aliased = MappedSelect.build(PSC, ITEM_BEAN, List.of("id", "OWNERCODE"), sb -> {
            aliasFromCalls.incrementAndGet();
            return sb.from("items", SampleItem.class);
        }, sb -> {
            aliasFinishCalls.incrementAndGet();
            return sb.build();
        });
        assertEquals(1, aliasFromCalls.get());
        assertEquals(1, aliasFinishCalls.get());
        assertTrue(aliased.query().contains("OWNERCODE"), aliased.query());
    }

    @Test
    void mixedRendersEachColumnOnceAndPreservesOrderForDuplicatesAndRawExpressions() {
        final AtomicInteger fromCalls = new AtomicInteger();
        final AtomicInteger finishCalls = new AtomicInteger();
        final String expectedCol1 = stripSelectFrom(MappedSelect.column(PSC, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(),
                " FROM items");
        final String expectedCol0 = stripSelectFrom(MappedSelect.column(PSC, ITEM_BEAN, "ownerCode").from("items", SampleItem.class).build().query(),
                " FROM items");

        final SP duplicateAlias = MappedSelect.build(PSC, ITEM_BEAN, List.of("ownerCode", "OWNERCODE"), sb -> {
            fromCalls.incrementAndGet();
            return sb.from("items", SampleItem.class);
        }, sb -> {
            finishCalls.incrementAndGet();
            return sb.build();
        });

        // 1 template + 1 remaining column (col 1) + 1 final render (col 0) = 3 total from() calls (col 0 not rendered twice).
        assertEquals(3, fromCalls.get());
        assertEquals(1, finishCalls.get());
        assertEquals("SELECT " + expectedCol0 + ", " + expectedCol1 + " FROM items", duplicateAlias.query());

        // Raw expression before mismatch must bypass withAliases() and preserve encounter order.
        final SP rawBeforeMismatch = MappedSelect.build(PSC, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                SqlBuilder::build);
        assertEquals("SELECT COUNT(*), " + expectedCol1 + " FROM items", rawBeforeMismatch.query());
    }

    @Test
    void mixedAnchorsSplicingToOuterSelectSkippingLeadingCte() {
        final String expectedCol1 = stripSelectFrom(MappedSelect.column(PSC, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(),
                " FROM items");
        final String ctePrefix = "WITH cte AS (SELECT id FROM items) ";

        final SP result = MappedSelect.build(PSC, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class), sb -> {
            final SP inner = sb.build();
            return new SP(ctePrefix + inner.query() + " WHERE id = ?", ImmutableList.of(42L));
        });

        assertEquals(ctePrefix + "SELECT COUNT(*), " + expectedCol1 + " FROM items WHERE id = ?", result.query());
        assertEquals(List.of(42L), result.parameters());
    }

    @Test
    void mixedPreservesDistinctAndSkipsSubqueryFromInFirstColumn() {
        final String expectedCol1 = stripSelectFrom(MappedSelect.column(PSC, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(),
                " FROM items");
        final String subqueryExpr = "(SELECT COUNT(*) FROM items) AS total";

        final SP distinctResult = MappedSelect.build(PSC, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class), sb -> {
            final SP inner = sb.build();
            return new SP(inner.query().replaceFirst("^SELECT ", "SELECT DISTINCT "), ImmutableList.empty());
        });
        assertEquals("SELECT DISTINCT COUNT(*), " + expectedCol1 + " FROM items", distinctResult.query());

        final SP subqueryResult = MappedSelect.build(PSC, ITEM_BEAN, List.of(subqueryExpr, "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                SqlBuilder::build);
        assertEquals("SELECT " + subqueryExpr + ", " + expectedCol1 + " FROM items", subqueryResult.query());
    }

    @Test
    void mixedSkipsPostgreSqlDollarQuotedLiteralsWithoutMisidentifyingPositionalParamsOrIdentifiers() {
        final String expectedCol1 = stripSelectFrom(MappedSelect.column(PSC, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(),
                " FROM items");

        final String untagged = "$$ FROM items $$ AS note";
        final SP untaggedResult = MappedSelect.build(PSC, ITEM_BEAN, List.of(untagged, "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                SqlBuilder::build);
        assertEquals("SELECT " + untagged + ", " + expectedCol1 + " FROM items", untaggedResult.query());

        final String tagged = "$tag_1$ FROM items $tag_1$ AS note";
        final SP taggedResult = MappedSelect.build(PSC, ITEM_BEAN, List.of(tagged, "OWNERCODE"), sb -> sb.from("items", SampleItem.class), SqlBuilder::build);
        assertEquals("SELECT " + tagged + ", " + expectedCol1 + " FROM items", taggedResult.query());

        final String cteWithDollarSelect = "WITH c AS (SELECT $$ SELECT $$ AS s) ";
        final SP cteDollarResult = MappedSelect.build(PSC, ITEM_BEAN, List.of(tagged, "OWNERCODE"), sb -> sb.from("items", SampleItem.class), sb -> {
            final SP inner = sb.build();
            return new SP(cteWithDollarSelect + inner.query(), ImmutableList.empty());
        });
        assertEquals(cteWithDollarSelect + "SELECT " + tagged + ", " + expectedCol1 + " FROM items", cteDollarResult.query());

        // Positional PostgreSQL parameter ($1) and identifier containing '$' (col$a$b) must NOT be treated as dollar quotes.
        final String positionalAndIdent = "COALESCE(col$a$b, $1) AS val";
        final SP nonDollarResult = MappedSelect.build(PSC, ITEM_BEAN, List.of(positionalAndIdent, "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                SqlBuilder::build);
        assertEquals("SELECT " + positionalAndIdent + ", " + expectedCol1 + " FROM items", nonDollarResult.query());
    }

    @Test
    void mixedRejectsMalformedTemplateOrGeneratedPartWithIllegalStateException() {
        // Template missing " FROM "
        final IllegalStateException missingFrom = assertThrows(IllegalStateException.class,
                () -> MappedSelect.build(PSC, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb, SqlBuilder::build));
        assertTrue(missingFrom.getMessage().toLowerCase().contains("from"), missingFrom.getMessage());

        // Non-SELECT template
        final IllegalStateException nonSelectTemplate = assertThrows(IllegalStateException.class,
                () -> MappedSelect.build(PSC, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> PSC.deleteFrom("items"), SqlBuilder::build));
        assertTrue(nonSelectTemplate.getMessage().contains("Unexpected SELECT template"), nonSelectTemplate.getMessage());

        // Generated part for column 1 does not end with the template's FROM clause
        final AtomicInteger callCount = new AtomicInteger();
        final IllegalStateException badPart = assertThrows(IllegalStateException.class,
                () -> MappedSelect.build(PSC, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> {
                    if (callCount.getAndIncrement() == 0) {
                        return sb.from("items", SampleItem.class);
                    }
                    return sb.from("other_table", SampleItem.class);
                }, SqlBuilder::build));
        assertTrue(badPart.getMessage().contains("Unexpected SELECT clause generated for column 'OWNERCODE'"), badPart.getMessage());

        // Finish drops the outer SELECT/FROM anchor
        final IllegalStateException missingOuterFrom = assertThrows(IllegalStateException.class, () -> MappedSelect.build(PSC, ITEM_BEAN,
                List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class), sb -> new SP("SELECT 1", ImmutableList.empty())));
        assertTrue(missingOuterFrom.getMessage().contains("Cannot locate the SELECT projection"), missingOuterFrom.getMessage());
    }

    private static String stripSelectFrom(final String sql, final String fromClause) {
        assertTrue(sql.startsWith("SELECT ") && sql.endsWith(fromClause), sql);
        return sql.substring("SELECT ".length(), sql.length() - fromClause.length());
    }
}
