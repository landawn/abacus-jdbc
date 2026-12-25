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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.ResultSetMetaData;
import java.sql.SQLException;
import java.util.AbstractCollection;
import java.util.Iterator;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.stream.Stream;

import javax.sql.DataSource;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.Mockito;

import com.landawn.abacus.annotation.Column;
import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.annotation.Table;
import com.landawn.abacus.jdbc.dao.CrudDao;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.BeanInfo;
import com.landawn.abacus.query.AbstractQueryBuilder.SP;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.SqlBuilder;
import com.landawn.abacus.query.SqlDialect;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.ImmutableList;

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

        final SP singleAlias = MappedSelect.build(PSC, ITEM_BEAN, List.of("OWNERCODE"), sb -> sb.from("items", SampleItem.class), SqlBuilder::build);
        assertEquals(MappedSelect.column(PSC, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(), singleAlias.query());
    }

    @ParameterizedTest
    @ValueSource(strings = { "OWNERCODE", "ownerCode", "COUNT(*)" })
    void projectionUsesOneEncounterOrderEvenIfIteratorsDisagree(final String secondColumn) {
        final List<String> firstOrder = List.of("id", secondColumn);
        final AbstractCollection<String> names = new AbstractCollection<>() {
            private boolean first = true;

            @Override
            public Iterator<String> iterator() {
                final List<String> order = first ? firstOrder : firstOrder.reversed();
                first = false;
                return order.iterator();
            }

            @Override
            public int size() {
                return firstOrder.size();
            }
        };

        final SP expected = MappedSelect.build(PSC, ITEM_BEAN, firstOrder, sb -> sb.from("items", SampleItem.class), SqlBuilder::build);
        final SP actual = MappedSelect.build(PSC, ITEM_BEAN, names, sb -> sb.from("items", SampleItem.class), SqlBuilder::build);
        assertEquals(expected.query(), actual.query());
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

        // Duplicate canonical column before mismatch enters withAliases() and falls back to mixed().
        final String expectedIdCol = stripSelectFrom(MappedSelect.column(PSC, ITEM_BEAN, "id").from("items", SampleItem.class).build().query(), " FROM items");
        final SP duplicateBeforeMismatch = MappedSelect.build(PSC, ITEM_BEAN, List.of("id", "id", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                SqlBuilder::build);
        assertEquals("SELECT " + expectedIdCol + ", " + expectedIdCol + ", " + expectedCol1 + " FROM items", duplicateBeforeMismatch.query());

        // A raw expression after a mismatch also requires a mixed projection.
        final SP unmappedAfterMismatch = MappedSelect.build(PSC, ITEM_BEAN, List.of("OWNERCODE", "COUNT(*)"), sb -> sb.from("items", SampleItem.class),
                SqlBuilder::build);
        assertEquals("SELECT " + expectedCol1 + ", COUNT(*) FROM items", unmappedAfterMismatch.query());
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
    void mixedKeepsComparisonsWithColumnsOfTheSameTableIntact() {
        final Dsl pg = dslFor("PostgreSQL", "16");
        assertMixedExpression(pg, "id IS DISTINCT FROM items.id AS changed");
        assertMixedExpression(pg, "id IS NOT DISTINCT FROM items.id AS unchanged");
    }

    @ParameterizedTest
    @ValueSource(strings = { "id iS /* note */ nOt\nDiStInCt FROM items.id AS unchanged", "items.distinct" })
    void mixedRecognizesOnlyTheComparisonTokensBeforeFrom(final String expression) {
        final String mapped = stripSelectFrom(MappedSelect.column(PSC, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(), " FROM items");
        final SP result = MappedSelect.build(PSC, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                sb -> new SP(sb.build().query().replace("COUNT(*)", expression), ImmutableList.empty()));
        assertEquals("SELECT " + expression + ", " + mapped + " FROM items", result.query());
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

    // Supply malformed SQL through finish so the scanner sees it even when the builder rejects an open quote in from().
    @ParameterizedTest
    @ValueSource(strings = { "", "   ", "SELECT", "WITH", "WITHER c AS (SELECT 1) SELECT 1 FROM items", "UPDATE items SET id = 0", "/* no statement */",
            "-- no statement", "WITH sample AS (SELECT 1) $unfinished", "SELECT 'unfinished", "SELECT 'unfinished FROM items",
            "SELECT 'unfinished [ FROM items", "SELECT 'only a literal'", "SELECT name FROM items_extra" })
    void mixed_rejectsMissingOuterProjectionOrPartialTableName(final String sql) {
        final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> MappedSelect.build(PSC, ITEM_BEAN,
                List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class), sb -> new SP(sql, ImmutableList.empty())));

        assertEquals("Cannot locate the SELECT projection in: " + sql, failure.getMessage());
    }

    @Test
    void mixed_rejectsBuilderReturningSelectWithoutFrom() {
        final SqlBuilder incomplete = Mockito.mock(SqlBuilder.class);
        Mockito.when(incomplete.build()).thenReturn(new SP("SELECT 1", ImmutableList.empty()));

        final IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> MappedSelect.build(PSC, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> incomplete, SqlBuilder::build));

        assertEquals("Cannot locate the FROM clause in: SELECT 1", failure.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = { "SELECT x", "DELETE FROM items" })
    void mixed_rejectsTooShortOrNonSelectGeneratedColumns(final String invalidPart) {
        final SqlBuilder incomplete = Mockito.mock(SqlBuilder.class);
        Mockito.when(incomplete.build()).thenReturn(new SP("SELECT 1 FROM items", ImmutableList.empty()), new SP(invalidPart, ImmutableList.empty()));

        final IllegalStateException failure = assertThrows(IllegalStateException.class,
                () -> MappedSelect.build(PSC, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> incomplete, SqlBuilder::build));

        assertEquals("Unexpected SELECT clause generated for column 'OWNERCODE': " + invalidPart, failure.getMessage());
    }

    @ParameterizedTest
    @ValueSource(strings = { "$arg + $1", "$_Tag8$ FROM items $_Tag8$", "$Ä$ FROM items $Ä$", "$A9$ FROM items $A9$", "$parameter::integer" })
    void mixed_distinguishesDollarTagsFromParameterNames(final String expression) {
        final Dsl postgres = dslFor("PostgreSQL", "16");
        final String mapped = stripSelectFrom(MappedSelect.column(postgres, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(),
                " FROM items");
        final SP result = MappedSelect.build(postgres, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                sb -> new SP("SELECT " + expression + " FROM items", ImmutableList.empty()));
        assertEquals("SELECT " + expression + ", " + mapped + " FROM items", result.query());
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

    @Test
    void mixedHandlesSqlArrayExpressionsWithoutConfusingThemForBracketedIdentifiers() {
        final Dsl pgDsl = dslFor("PostgreSQL", "16");
        final String expectedCol1 = stripSelectFrom(MappedSelect.column(pgDsl, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(),
                " FROM items");

        for (final String arrayExpr : List.of("ARRAY['] FROM items'] AS a", "ARRAY[ARRAY[1]] AS b", "ARRAY[']'] AS c", "arr[idx[1]] AS d")) {
            final SP pgResult = MappedSelect.build(pgDsl, ITEM_BEAN, List.of(arrayExpr, "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                    SqlBuilder::build);
            assertEquals("SELECT " + arrayExpr + ", " + expectedCol1 + " FROM items", pgResult.query(), arrayExpr);

            final SP defaultResult = MappedSelect.build(PSC, ITEM_BEAN, List.of(arrayExpr, "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                    SqlBuilder::build);
            assertEquals("SELECT " + arrayExpr + ", " + expectedCol1 + " FROM items", defaultResult.query(), arrayExpr);
        }

        // Array constructor inside a leading WITH CTE containing ']' and SELECT must not break outer SELECT anchoring.
        final String cteWithArray = "WITH c AS (SELECT ARRAY['] SELECT'] AS s FROM items) ";
        final SP cteResult = MappedSelect.build(pgDsl, ITEM_BEAN, List.of("ARRAY['] FROM items'] AS a", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                sb -> {
                    final SP inner = sb.build();
                    return new SP(cteWithArray + inner.query(), ImmutableList.empty());
                });
        assertEquals(cteWithArray + "SELECT ARRAY['] FROM items'] AS a, " + expectedCol1 + " FROM items", cteResult.query());
    }

    @Test
    void mixedScansStandaloneArraysAndSubscriptsWithTheDialectEscapeRules() {
        for (final String product : List.of("DuckDB", "Snowflake")) {
            assertMixedExpression(dslFor(product, "1"), "['] FROM items'] AS a");
            assertMixedExpression(dslFor(product, "1"), "[['] FROM items']] AS a");
        }
        final Dsl snowflake = dslFor("Snowflake", "1");
        assertMixedExpression(snowflake, "arr['a\\' ] FROM items'] AS a");
        assertMixedExpression(snowflake, "arr[$tag$] AS a");
        // A bracket-identifier fallback would stop at the first ']' inside the subscript literal.
        assertMixedExpression(snowflake, "arr[$tag$ + '] FROM items'] AS a");
        assertMixedExpression(snowflake, "$tag$ AS identifier");
        final Dsl h2 = dslFor("H2", "2");
        assertMixedExpression(h2, "arr[$tag$] AS a");
        assertMixedExpression(h2, "arr[$tag$ + '] FROM items'] AS a");
        assertMixedExpression(h2, "'it''s FROM items' AS a");
        assertMixedExpression(h2, "1 + colE'path\\'");
        assertMixedExpression(h2, "E'path\\' AS a");
        assertMixedWithPredicate(h2, "E'path\\' AS a", "E'path\\' AS a");
    }

    @ParameterizedTest
    @ValueSource(strings = { "PostgreSQL", "DuckDB", "CockroachDB" })
    void mixed_skipsFromInsideContinuedEscapeString(final String product) {
        // The continuation inherits E from the first segment. Its escaped quote does not end the literal.
        assertMixedExpression(dslFor(product, "16"), "E'line'\n'it\\'s FROM items' AS note");
    }

    @ParameterizedTest
    @ValueSource(strings = { "JSON_EXTRACT(doc, '$.a')", "doc ->> '$.name'", "CASE WHEN tags[1] = 'faq' THEN 1 END", "json_get(doc, '$.\"a b\"')",
            "  JSON_EXTRACT(doc, '$.b')\u3000" })
    void mixedAcceptsTheBuildersImplicitLabelWithoutRenderingTheFirstColumnAgain(final String expression) {
        final String mapped = stripSelectFrom(MappedSelect.column(PSC, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(), " FROM items");
        final String rendered = stripSelectFrom(PSC.select(expression).from("items", SampleItem.class).build().query(), " FROM items");
        final String predicate = " WHERE note = ' FROM items '";
        final AtomicInteger fromCalls = new AtomicInteger();
        final SP result = MappedSelect.build(PSC, ITEM_BEAN, List.of(expression, "OWNERCODE"), sb -> {
            fromCalls.incrementAndGet();
            return sb.from("items", SampleItem.class);
        }, sb -> new SP(sb.build().query() + predicate, ImmutableList.empty()));

        assertEquals("SELECT " + rendered + ", " + mapped + " FROM items" + predicate, result.query());
        // The template, the second column and the finished first column. Verifying the first column rendered it once more.
        assertEquals(3, fromCalls.get(), rendered);
    }

    @Test
    void anEarlierIdenticalLabelStillRequiresTheFullCheck() {
        final String expression = "JSON_EXTRACT(doc, '$.a')";
        final String mapped = stripSelectFrom(MappedSelect.column(PSC, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(), " FROM items");
        final String rendered = stripSelectFrom(PSC.select(expression).from("items", SampleItem.class).build().query(), " FROM items");
        final String cte = "WITH c AS (SELECT " + rendered + " FROM items) ";
        final AtomicInteger fromCalls = new AtomicInteger();
        final SP result = MappedSelect.build(PSC, ITEM_BEAN, List.of(expression, "OWNERCODE"), sb -> {
            fromCalls.incrementAndGet();
            return sb.from("items", SampleItem.class);
        }, sb -> new SP(cte + sb.build().query(), ImmutableList.empty()));

        assertEquals(cte + "SELECT " + rendered + ", " + mapped + " FROM items", result.query());
        assertEquals(4, fromCalls.get());

        // The builder's label omits a leading DISTINCT, so such an expression is still verified by rendering it.
        final AtomicInteger explicitCalls = new AtomicInteger();
        final SP explicit = MappedSelect.build(PSC, ITEM_BEAN, List.of("DISTINCT " + expression, "OWNERCODE"), sb -> {
            explicitCalls.incrementAndGet();
            return sb.from("items", SampleItem.class);
        }, SqlBuilder::build);
        assertEquals(PSC.select("DISTINCT " + expression).from("items", SampleItem.class).build().query().replace(" FROM items", ", " + mapped + " FROM items"),
                explicit.query());
        assertEquals(4, explicitCalls.get());
    }

    @Test
    void mixedIgnoresParenthesesAndFromInsideASnowflakeSlashComment() {
        // Snowflake reads // as a line comment. The scan used to close the CTE at the ')' in the comment and
        // splice the remaining columns into the CTE before its "FROM items".
        final Dsl snowflake = dslFor("Snowflake", "9");
        final String mapped = stripSelectFrom(MappedSelect.column(snowflake, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(),
                " FROM items");
        for (final String cte : List.of("WITH c AS (SELECT 1 // ) SELECT x FROM items\n AS a FROM items) ",
                "WITH c AS (SELECT 1 // ) SELECT x FROM items\r ) SELECT y FROM items\n AS a FROM items) ")) {
            final SP result = MappedSelect.build(snowflake, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                    sb -> new SP(cte + sb.build().query(), ImmutableList.empty()));
            assertEquals(cte + "SELECT COUNT(*), " + mapped + " FROM items", result.query());
        }
        assertMixedExpression(snowflake, "'a // FROM items' AS note");
    }

    @ParameterizedTest
    @ValueSource(strings = { "E'path\\' AS note", "'it\\'s FROM items' AS note", "\"it\\\"s FROM items\" AS note", "q'[a' FROM items 'b]' AS note",
            "NQ'{a' FROM items 'b}' AS note", "['] FROM items'][1]", "$price$ AS p", "(SELECT e'path\\' FROM items)", "0 + array [item's total]",
            "'it\\'s FROM items' || $$'$$ AS note", "[$tag$'] FROM items $tag$][1]" })
    void mixedWithoutConfiguredDialectPreservesTheWholeFirstExpression(final String expression) {
        final String mapped = stripSelectFrom(MappedSelect.column(PSC, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(), " FROM items");
        final AtomicInteger finishes = new AtomicInteger();
        final String prefix = "WITH c AS (SELECT id FROM items) ";
        final SP result = MappedSelect.build(PSC, ITEM_BEAN, List.of(expression, "OWNERCODE"), sb -> sb.from("items", SampleItem.class), sb -> {
            finishes.incrementAndGet();
            final SP finished = sb.distinct().where(Filters.eq("id", 42L)).build();
            return new SP(prefix + finished.query(), finished.parameters());
        });

        assertEquals(prefix + "SELECT DISTINCT " + expression + ", " + mapped + " FROM items WHERE id = ?", result.query());
        assertEquals(List.of(42L), result.parameters());
        assertEquals(1, finishes.get());
    }

    @Test
    void mixedWithoutConfiguredDialectMatchesTheMappedExpression() {
        assertMixedWithPredicate(PSC, "ownerCode || $$ FROM items $$ AS note", "owner_code || $$ FROM items $$ AS note");
        assertMixedWithPredicate(PSC, "  ownerCode || q'[a' FROM items 'b]' AS note  ", "owner_code || q'[a' FROM items 'b]' AS note");
    }

    @Test
    void mixedWithoutConfiguredDialectKeepsAnIdenticalSubqueryProjectionIntact() {
        final String mapped = stripSelectFrom(MappedSelect.column(PSC, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(), " FROM items");
        final String expression = "'it\\'s FROM items'";
        final String subquery = " WHERE EXISTS (SELECT " + expression + " FROM items)";
        final SP result = MappedSelect.build(PSC, ITEM_BEAN, List.of(expression, "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                sb -> new SP(sb.build().query() + subquery, ImmutableList.empty()));

        assertEquals("SELECT " + expression + ", " + mapped + " FROM items" + subquery, result.query());
    }

    @Test
    void mixedLeavesAnIdenticalProjectionInsideDistinctOnAlone() {
        final AtomicInteger fromCalls = new AtomicInteger();
        final String mapped = stripSelectFrom(MappedSelect.column(PSC, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(), " FROM items");
        final SP result = MappedSelect.build(PSC, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> {
            fromCalls.incrementAndGet();
            return sb.from("items", SampleItem.class);
        }, sb -> sb.distinctOn("(SELECT COUNT(*) FROM items)").build());

        assertEquals("SELECT DISTINCT ON ((SELECT COUNT(*) FROM items)) COUNT(*), " + mapped + " FROM items", result.query());
        assertEquals(3, fromCalls.get());
    }

    @ParameterizedTest
    @ValueSource(strings = { "COUNT($price$", "(E'path\\'", "q'[a' FROM items 'b'" })
    void mixedDoesNotAcceptAnIncompleteProjection(final String expression) {
        assertThrows(IllegalStateException.class,
                () -> MappedSelect.build(PSC, ITEM_BEAN, List.of(expression, "OWNERCODE"), sb -> sb.from("items", SampleItem.class), SqlBuilder::build));
    }

    @Test
    void mixedTreatsSQLiteBracketsAfterArrayAsAnAlias() {
        assertMixedExpression(dslFor("SQLite", "3"), "1 + array [item's total]");
    }

    @Test
    void mixedTreatsSQLiteSingleQuotedAliasAfterEAsAnIdentifier() {
        final Dsl sqlite = dslFor("SQLite", "3");
        assertMixedExpression(sqlite, "1 + e'path\\'");
        assertMixedWithPredicate(sqlite, "1 + E'path\\'", "1 + E'path\\'");
    }

    @Test
    void mixedSupportsMySqlProjectionsWithAndWithoutBackslashEscapes() {
        for (final Dsl dsl : List.of(dslFor("MySQL", "8"), dslFor("MariaDB", "11"))) {
            for (final String expression : List.of("'C:\\' AS path", "\"C:\\\" AS path", "'it\\'s FROM items' AS note", "\"it\\\"s FROM items\" AS note")) {
                assertMixedExpression(dsl, expression);
            }

            final String path = "'C:\\' AS path";
            assertMixedWithPredicate(dsl, path, path);
            assertMixedWithPredicate(dsl, "  " + path + "  ", path);
            assertMixedWithPredicate(dsl, "\"C:\\\" AS path  ", "\"C:\\\" AS path");
            assertMixedWithPredicate(dsl, "  'it\\'s FROM items' AS note ", "'it\\'s FROM items' AS note");

            final String mapped = stripSelectFrom(MappedSelect.column(dsl, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(),
                    " FROM items");
            final String cte = "WITH paths AS (SELECT 'C:\\' AS path) ";
            final SP withCte = MappedSelect.build(dsl, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                    sb -> new SP(cte + sb.build().query() + " WHERE id = ?", ImmutableList.of(1L)));
            assertEquals(cte + "SELECT COUNT(*), " + mapped + " FROM items WHERE id = ?", withCte.query());
            assertEquals(List.of(1L), withCte.parameters());

            // In NO_BACKSLASH_ESCAPES mode the second literal contains a decoy outer SELECT.
            final String misleadingCte = "WITH paths AS (SELECT 'C:\\' AS path, ' ) SELECT junk FROM items ' AS note) ";
            final String first = stripSelectFrom(MappedSelect.column(dsl, ITEM_BEAN, "ownerCode").from("items", SampleItem.class).build().query(),
                    " FROM items");
            final SP ambiguous = MappedSelect.build(dsl, ITEM_BEAN, List.of("ownerCode", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                    sb -> new SP(misleadingCte + sb.build().query() + " WHERE id = ?", ImmutableList.of(1L)));
            assertEquals(misleadingCte + "SELECT " + first + ", " + mapped + " FROM items WHERE id = ?", ambiguous.query());
            assertEquals(List.of(1L), ambiguous.parameters());
        }
    }

    @Test
    void mysqlCteDecoysCannotMatchASuffixOrRepeatTheWholeProjection() {
        for (final Dsl dsl : List.of(dslFor("MySQL", "8"), dslFor("MariaDB", "11"))) {
            final String mapped = stripSelectFrom(MappedSelect.column(dsl, ITEM_BEAN, "OWNERCODE").from("items").build().query(), " FROM items");
            for (final String first : List.of("id", "1", "abs(id)")) {
                final String prefix = switch (first) {
                    case "id" -> "val";
                    case "1" -> "1";
                    default -> "my";
                };
                for (final String decoy : List.of(prefix + first, first)) {
                    // Both modes can expose a SELECT inside a literal when read using the other mode.
                    for (final String start : List.of("'C:\\' AS path, '", "'it\\'s")) {
                        final String cte = "WITH c AS (SELECT " + start + " ) SELECT " + decoy + " FROM items ' AS note) ";
                        final SP result = MappedSelect.build(dsl, ITEM_BEAN, List.of(first, "OWNERCODE", "COUNT(*)"), sb -> sb.from("items"),
                                sb -> new SP(cte + sb.build().query() + " WHERE name = 'end' AND id = ?", ImmutableList.of(42L)));
                        assertEquals(cte + "SELECT " + first + ", " + mapped + ", COUNT(*) FROM items WHERE name = 'end' AND id = ?", result.query());
                        assertEquals(List.of(42L), result.parameters());
                    }
                }
            }

            final String id = stripSelectFrom(MappedSelect.column(dsl, ITEM_BEAN, "id").from("items", SampleItem.class).build().query(), " FROM items");
            final String cte = "WITH c AS (SELECT 'C:\\' AS path, ' ) SELECT val" + id + " FROM items ' AS note) ";
            final SP aliased = MappedSelect.build(dsl, ITEM_BEAN, List.of("id", "OWNERCODE", "COUNT(*)"), sb -> sb.from("items", SampleItem.class),
                    sb -> new SP(cte + sb.build().query(), ImmutableList.empty()));
            final String owner = stripSelectFrom(MappedSelect.column(dsl, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(),
                    " FROM items");
            assertEquals(cte + "SELECT " + id + ", " + owner + ", COUNT(*) FROM items", aliased.query());

            // In the wrong mode the hash hides the remainder of the SQL, so both scans have
            // balanced tails and identical first projections. Guessing could change a literal.
            final String ambiguous = "WITH c AS (SELECT 'C:\\' AS path, ' ) SELECT 1 FROM items # ' AS note) ";
            final IllegalStateException failure = assertThrows(IllegalStateException.class, () -> MappedSelect.build(dsl, ITEM_BEAN, List.of("1", "OWNERCODE"),
                    sb -> sb.from("items"), sb -> new SP(ambiguous + sb.build().query(), ImmutableList.empty())));
            assertTrue(failure.getMessage().contains("Ambiguous MySQL SELECT projection"));

            // An unterminated block comment in the wrong escape reading makes that tail unbalanced, not balanced.
            final String noBackslashBlockComment = "WITH c AS (SELECT 'C:\\' AS path, ' ) SELECT 1 FROM items /* ' AS note) ";
            final SP noBackslashResult = MappedSelect.build(dsl, ITEM_BEAN, List.of("1", "OWNERCODE"), sb -> sb.from("items"),
                    sb -> new SP(noBackslashBlockComment + sb.build().query(), ImmutableList.empty()));
            assertEquals(noBackslashBlockComment + "SELECT 1, " + mapped + " FROM items", noBackslashResult.query());

            final String escapedBlockComment = "WITH c AS (SELECT 'it\\'s ) SELECT 1 FROM items ' AS note) ";
            final SP escapedResult = MappedSelect.build(dsl, ITEM_BEAN, List.of("1", "OWNERCODE"), sb -> sb.from("items"),
                    sb -> new SP(escapedBlockComment + sb.build().query() + " WHERE note = '/* note'", ImmutableList.empty()));
            assertEquals(escapedBlockComment + "SELECT 1, " + mapped + " FROM items WHERE note = '/* note'", escapedResult.query());
        }
    }

    public record MySqlTailItem(long ownerCode) {
    }

    @ParameterizedTest
    @ValueSource(strings = { ")", "(" })
    void unbalancedDecoyInALiteralDoesNotCaptureTheOuterProjection(final String unmatched) {
        final Dsl dsl = dslFor("MySQL", "8");
        final BeanInfo bean = ParserUtil.getBeanInfo(MySqlTailItem.class);
        // With NO_BACKSLASH_ESCAPES the backslash ends a path. In the other reading the note
        // exposes an identical SELECT, but the rest of that apparent query has unmatched parentheses.
        final String prefix = "WITH c AS (SELECT 'C:\\' AS path, ' ) SELECT 1 FROM items " + unmatched + " # ' AS note) ";
        final String predicate = " WHERE (`id` = ? AND \"tag\" = ')')";
        final SP result = MappedSelect.build(dsl, bean, List.of("1", "OWNERCODE"), builder -> builder.from("items"),
                builder -> new SP(prefix + builder.build().query() + predicate, ImmutableList.of(7L)));

        final String mapped = MappedSelect.column(dsl, bean, "OWNERCODE").from("items").build().query();
        assertEquals(prefix + "SELECT 1, " + mapped.substring("SELECT ".length()) + predicate, result.query());
        assertEquals(List.of(7L), result.parameters());
    }

    @Test
    void unspecifiedDialectRejectsCteSuffixDecoyAndRecoversOracleMysqlAndNestedCommentCtes() {
        final String mapped = stripSelectFrom(MappedSelect.column(PSC, ITEM_BEAN, "OWNERCODE").from("items").build().query(), " FROM items");
        final String suffixDecoy = "WITH c AS (SELECT 'path\\' ) SELECT foo[x] FROM items ' AS s) SELECT [x] FROM items";
        final SP suffixResult = MappedSelect.build(PSC, ITEM_BEAN, List.of("[x]", "OWNERCODE"), sb -> sb.from("items"),
                sb -> new SP(suffixDecoy, ImmutableList.empty()));
        assertEquals("WITH c AS (SELECT 'path\\' ) SELECT foo[x] FROM items ' AS s) SELECT [x], " + mapped + " FROM items", suffixResult.query());

        for (final String cteExpr : List.of("q'[it's )]'", "'it\\'s )'", "/* a /* ) */ */ 1")) {
            final String prefix = "WITH c AS (SELECT " + cteExpr + " AS v) ";
            final SP recovered = MappedSelect.build(PSC, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items"),
                    sb -> new SP(prefix + sb.build().query(), ImmutableList.empty()));
            assertEquals(prefix + "SELECT COUNT(*), " + mapped + " FROM items", recovered.query());
        }
    }

    @Test
    void mixedRespectsDialectSpecificCommentsAndEscapes() {
        // Flat block comments on MySQL, Oracle, and SQLite end at the first '*/' even when '/*' appears inside.
        for (final Dsl flatDsl : List.of(dslFor("MySQL", "8"), dslFor("Oracle", "19"), dslFor("SQLite", "3"))) {
            final String expectedCol1 = stripSelectFrom(MappedSelect.column(flatDsl, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(),
                    " FROM items");
            final String flatCommentExpr = "/* /x/* */ id";
            final SP result = MappedSelect.build(flatDsl, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class), sb -> {
                final SP inner = sb.build();
                return new SP(inner.query().replace("COUNT(*)", flatCommentExpr), ImmutableList.empty());
            });
            assertEquals("SELECT " + flatCommentExpr + ", " + expectedCol1 + " FROM items", result.query());
        }

        // Nested block comments on PostgreSQL, H2, and SQL Server keep outer comment open after inner '*/' so
        // 'FROM items' (and CTE ') SELECT') between the two closing '*/' markers remain commented out.
        for (final Dsl nestedDsl : List.of(dslFor("PostgreSQL", "16"), dslFor("H2", "2"), dslFor("Microsoft SQL Server", "16"))) {
            final String expectedCol1 = stripSelectFrom(MappedSelect.column(nestedDsl, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(),
                    " FROM items");
            final String nestedCommentExpr = "/* outer /* inner */ FROM items */ id";
            final SP result = MappedSelect.build(nestedDsl, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class), sb -> {
                final SP inner = sb.build();
                return new SP(inner.query().replace("COUNT(*)", nestedCommentExpr), ImmutableList.empty());
            });
            assertEquals("SELECT " + nestedCommentExpr + ", " + expectedCol1 + " FROM items", result.query());

            final String nestedCtePrefix = "WITH c AS (/* outer /* inner */ ) SELECT */ SELECT 1 FROM items) ";
            final SP cteResult = MappedSelect.build(nestedDsl, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class), sb -> {
                final SP inner = sb.build();
                return new SP(nestedCtePrefix + inner.query().replace("COUNT(*)", nestedCommentExpr), ImmutableList.empty());
            });
            assertEquals(nestedCtePrefix + "SELECT " + nestedCommentExpr + ", " + expectedCol1 + " FROM items", cteResult.query());
        }

        // H2 '//' line comments hide 'FROM items' and leading '//' comments before SELECT.
        final Dsl h2Dsl = dslFor("H2", "2");
        final String h2Col1 = stripSelectFrom(MappedSelect.column(h2Dsl, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(),
                " FROM items");
        final String h2Expr = "1 // FROM items\n AS v";
        final SP h2Result = MappedSelect.build(h2Dsl, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class), sb -> {
            final SP inner = sb.build();
            return new SP("// SELECT\n" + inner.query().replace("COUNT(*)", h2Expr), ImmutableList.empty());
        });
        assertEquals("// SELECT\nSELECT " + h2Expr + ", " + h2Col1 + " FROM items", h2Result.query());

        // MySQL & MariaDB: '#' line comments (excluding '#{param}'), whitespace-delimited '--' comments, '--1' subtraction,
        // flat block comments, and '\'' / '\"' backslash escapes.
        for (final Dsl mysqlFamilyDsl : List.of(dslFor("MySQL", "8"), dslFor("MariaDB", "11"))) {
            final String mysqlCol1 = stripSelectFrom(
                    MappedSelect.column(mysqlFamilyDsl, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(), " FROM items");

            for (final String expr : List.of("1 # FROM items\n AS v", "1 -- FROM items\n AS v", "1--1 AS v", "/* /x/* */ id")) {
                final SP res = MappedSelect.build(mysqlFamilyDsl, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class), sb -> {
                    final SP inner = sb.build();
                    return new SP(inner.query().replace("COUNT(*)", expr), ImmutableList.empty());
                });
                assertEquals("SELECT " + expr + ", " + mysqlCol1 + " FROM items", res.query(), expr);
            }

            final String mysqlPlaceholderExpr = "#{param} AS v";
            final SP mysqlPlaceholderResult = MappedSelect.build(mysqlFamilyDsl, ITEM_BEAN, List.of(mysqlPlaceholderExpr, "OWNERCODE"),
                    sb -> sb.from("items", SampleItem.class), SqlBuilder::build);
            assertEquals("SELECT " + mysqlPlaceholderExpr + ", " + mysqlCol1 + " FROM items", mysqlPlaceholderResult.query());

            for (final String mysqlEscapeExpr : List.of("'it\\'s FROM items' AS note", "\"it\\\"s FROM items\" AS note", "`col\\` AS note")) {
                final SP result = MappedSelect.build(mysqlFamilyDsl, ITEM_BEAN, List.of(mysqlEscapeExpr, "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                        SqlBuilder::build);
                assertEquals("SELECT " + mysqlEscapeExpr + ", " + mysqlCol1 + " FROM items", result.query(), mysqlEscapeExpr);
            }
        }

        // PostgreSQL E'...' / e'...' backslash escapes.
        final Dsl pgDsl = dslFor("PostgreSQL", "16");
        final String pgCol1 = stripSelectFrom(MappedSelect.column(pgDsl, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(),
                " FROM items");
        for (final String pgEscapeExpr : List.of("E'it\\'s FROM items' AS note", "e'it\\'s FROM items' AS note", "'trailing\\' AS note")) {
            final SP result = MappedSelect.build(pgDsl, ITEM_BEAN, List.of(pgEscapeExpr, "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                    SqlBuilder::build);
            assertEquals("SELECT " + pgEscapeExpr + ", " + pgCol1 + " FROM items", result.query(), pgEscapeExpr);
        }
    }

    @Test
    void mixedHandlesQuotedLiteralsIdentifiersCommentsAndWordBoundaryChecks() {
        final String expectedCol1 = stripSelectFrom(MappedSelect.column(PSC, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(),
                " FROM items");

        // Doubled quote delimiters in single-quoted, double-quoted, and backtick-quoted tokens.
        for (final String quotedExpr : List.of("'a '' FROM items' AS s", "\"a \"\" FROM items\" AS d", "`a `` FROM items` AS b")) {
            final SP result = MappedSelect.build(PSC, ITEM_BEAN, List.of(quotedExpr, "OWNERCODE"), sb -> sb.from("items", SampleItem.class), SqlBuilder::build);
            assertEquals("SELECT " + quotedExpr + ", " + expectedCol1 + " FROM items", result.query(), quotedExpr);
        }

        // Bracket-quoted identifiers on SQL Server and SAP ASE ("Adaptive Server Enterprise"), including forms preceded
        // by ARRAY or an expression token where non-bracket dialects would treat '[' as an array opener.
        for (final Dsl bracketDsl : List.of(dslFor("Microsoft SQL Server", "16"), dslFor("Adaptive Server Enterprise", "16"))) {
            final String bracketCol1 = stripSelectFrom(MappedSelect.column(bracketDsl, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(),
                    " FROM items");
            for (final String bracketExpr : List.of("[a ]] FROM items] AS b", "ARRAY [a ' FROM items]", "col [a [b FROM items]")) {
                final SP bracketResult = MappedSelect.build(bracketDsl, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                        sb -> {
                            final SP inner = sb.build();
                            return new SP(inner.query().replace("COUNT(*)", bracketExpr), ImmutableList.empty());
                        });
                assertEquals("SELECT " + bracketExpr + ", " + bracketCol1 + " FROM items", bracketResult.query(), bracketExpr);
            }
        }
        // Discriminating check: on PostgreSQL (bracketIdentifiers == false), "ARRAY [a ' FROM items]" enters array mode
        // and the unclosed single quote consumes the real FROM clause.
        final Dsl pgBracketCheckDsl = dslFor("PostgreSQL", "16");
        assertThrows(IllegalStateException.class,
                () -> MappedSelect.build(pgBracketCheckDsl, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                        sb -> new SP(sb.build().query().replace("COUNT(*)", "ARRAY [a ' FROM items]"), ImmutableList.empty())));

        // '--' and '/* */' comments in leading position, inside CTEs, and in column 0.
        final String leadingAndCte = "/* lead SELECT */ -- line SELECT\nWITH c AS (/* SELECT */ SELECT 1 -- SELECT\n FROM items) ";
        final String col0WithComments = "1 /* FROM items */ -- FROM items\n AS v";
        final SP commentResult = MappedSelect.build(PSC, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class), sb -> {
            final SP inner = sb.build();
            return new SP(leadingAndCte + inner.query().replace("COUNT(*)", col0WithComments), ImmutableList.empty());
        });
        assertEquals(leadingAndCte + "SELECT " + col0WithComments + ", " + expectedCol1 + " FROM items", commentResult.query());

        // Word-boundary check (endsWithWord): ' FROM items_archive' at depth 0 must not match ' FROM items'.
        final SP wordBoundaryResult = MappedSelect.build(PSC, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class), sb -> {
            final SP inner = sb.build();
            return new SP(inner.query().replace("COUNT(*)", "x FROM items_archive, y"), ImmutableList.empty());
        });
        assertEquals("SELECT x FROM items_archive, y, " + expectedCol1 + " FROM items", wordBoundaryResult.query());
    }

    private static Stream<Arguments> dialectCteProjections() {
        final String escaped = "'it\\'s ) SELECT', \"it\\\"s ) SELECT\" # ) SELECT\n -- ) SELECT\n";
        return Stream.of(Arguments.of("MySQL", "8", escaped), Arguments.of("MariaDB", "11", escaped),
                Arguments.of("MySQL", "8", "1 # ) SELECT\r --\u007f) SELECT\r\n"), Arguments.of("MySQL", "8", "#{value} -- ) SELECT\r\n"),
                Arguments.of("MySQL", "8", "1 # note\r ) SELECT 9 FROM items\n"), Arguments.of("MariaDB", "11", "1 -- note\r ) SELECT 9 FROM items\n"),
                Arguments.of("CockroachDB", "24", "1 -- note\r ) SELECT 9 FROM items\n /* a /* ) SELECT */ b */"),
                Arguments.of("H2", "2", "$$ ) SELECT $$ // ) SELECT\n"), Arguments.of("H2", "2", "1 // ) SELECT\r"),
                // A finished statement can contain a PostgreSQL escape string even though the H2 builder uses standard quotes.
                Arguments.of("H2", "2", "E'it\\'s ) SELECT 9 FROM items'"),
                Arguments.of("HSQL Database Engine", "2.7", "1 -- first\n ) SELECT 9 FROM items\r\n"),
                Arguments.of("SQLite", "3", "1 -- first\r ) SELECT 9 FROM items\n"), Arguments.of("SQLite", "3", "$p::field(isn't)"),
                Arguments.of("SQLite", "3", ":p((field)"), Arguments.of("SQLite", "3", "@p(--)"), Arguments.of("SQLite", "3", "#p(/*)"),
                Arguments.of("H2", "2", "1 ||\u3000$$ ) SELECT 9 FROM items$$"), Arguments.of("H2", "2", "1 ||\u00a0$$ ) SELECT 9 FROM items$$"),
                Arguments.of("PostgreSQL", "16", "E'it\\'s ) SELECT'"), Arguments.of("PostgreSQL", "16", "e'it\\'s ) SELECT' /* a /* ) SELECT */ b */"),
                Arguments.of("PostgreSQL", "16", "e'line' -- next\n'it\\'s ) SELECT x FROM items'"),
                Arguments.of("PostgreSQL", "16", "6 # 3 /* division / ) SELECT */"), Arguments.of("DuckDB", "1", "7 // 2"),
                Arguments.of("H2", "2", "10 / 2 /* outer /* ) SELECT */ end */"), Arguments.of("Oracle", "19", "NQ'[it's ) SELECT]'"),
                Arguments.of("Oracle", "19", "Q'{it's ) SELECT}'"));
    }

    @ParameterizedTest(name = "{0} CTE {index}")
    @MethodSource("dialectCteProjections")
    void mixedIgnoresApparentOuterSelectInsideCte(final String product, final String version, final String projection) {
        final Dsl dsl = dslFor(product, version);
        final String mapped = stripSelectFrom(MappedSelect.column(dsl, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(), " FROM items");
        final String prefix = "WITH c AS (SELECT " + projection + " FROM items) ";
        final SP result = MappedSelect.build(dsl, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                sb -> new SP(prefix + sb.build().query(), ImmutableList.empty()));
        assertEquals(prefix + "SELECT COUNT(*), " + mapped + " FROM items", result.query());
    }

    @ParameterizedTest
    @ValueSource(strings = { "$p::field(isn't)", ":p((field)", "@p(--)", "#p(/*)" })
    void unspecifiedDialectFindsTheFullProjectionAfterASqliteParameter(final String parameter) {
        final String prefix = "WITH c AS (SELECT " + parameter + " FROM items) ";
        final String mapped = stripSelectFrom(MappedSelect.column(PSC, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(), " FROM items");
        final SP result = MappedSelect.build(PSC, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                sb -> new SP(prefix + sb.build().query(), ImmutableList.empty()));
        assertEquals(prefix + "SELECT COUNT(*), " + mapped + " FROM items", result.query());
    }

    @Test
    void mixedIgnoresFromInsideAnHsqldbLineComment() {
        final Dsl dsl = dslFor("HSQL Database Engine", "2.7");
        final String expression = "1 -- first\n FROM items\r\n + 3";
        final String mapped = stripSelectFrom(MappedSelect.column(dsl, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(), " FROM items");
        final SP result = MappedSelect.build(dsl, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                sb -> new SP(sb.build().query().replace("COUNT(*)", expression), ImmutableList.empty()));
        assertEquals("SELECT " + expression + ", " + mapped + " FROM items", result.query());
    }

    @Test
    void mixedRecognizesFromEndingInAQuotedIdentifier() {
        final Dsl dsl = dslFor("PostgreSQL", "16");
        final String table = "\"Item List\"";
        final String from = " FROM " + table;
        final String mapped = stripSelectFrom(MappedSelect.column(dsl, ITEM_BEAN, "OWNERCODE").from(table, SampleItem.class).build().query(), from);
        final SP result = MappedSelect.build(dsl, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from(table, SampleItem.class),
                sb -> new SP(sb.build().query() + " WHERE id = ?", ImmutableList.of(9L)));
        assertEquals("SELECT COUNT(*), " + mapped + from + " WHERE id = ?", result.query());
        assertEquals(List.of(9L), result.parameters());
    }

    @Test
    void mixedRejectsIncompleteQueriesAtEndOfInput() {
        final Dsl pgDsl = dslFor("PostgreSQL", "16");
        final Dsl h2Dsl = dslFor("H2", "2");
        assertThrows(IllegalStateException.class, () -> MappedSelect.build(h2Dsl, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"),
                sb -> sb.from("items", SampleItem.class), sb -> new SP("SELECT 1 // FROM items", ImmutableList.empty())));

        // EOF edge cases must fail cleanly with IllegalStateException (never StringIndexOutOfBoundsException).
        final Dsl mysqlDsl = dslFor("MySQL", "8");
        final Dsl oracleDsl = dslFor("Oracle", "19");
        for (final String eofSql : List.of("SELECT E'abc\\", "SELECT /* unclosed", "WITH c AS (SELECT 1) /* unclosed", "SELECT 1 --",
                "WITH c AS (SELECT 1) --")) {
            assertThrows(IllegalStateException.class, () -> MappedSelect.build(PSC, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"),
                    sb -> sb.from("items", SampleItem.class), sb -> new SP(eofSql, ImmutableList.empty())), eofSql);
        }
        for (final String pgEofSql : List.of("SELECT E'abc\\", "SELECT E'first'\n'it\\'s FROM items", "SELECT /* outer /* inner */", "SELECT $",
                "SELECT #{missing FROM items")) {
            assertThrows(IllegalStateException.class, () -> MappedSelect.build(pgDsl, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"),
                    sb -> sb.from("items", SampleItem.class), sb -> new SP(pgEofSql, ImmutableList.empty())), pgEofSql);
        }
        for (final String mysqlEofSql : List.of("SELECT 1 --", "WITH c AS (SELECT 1) --", "SELECT 1 #")) {
            assertThrows(IllegalStateException.class, () -> MappedSelect.build(mysqlDsl, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"),
                    sb -> sb.from("items", SampleItem.class), sb -> new SP(mysqlEofSql, ImmutableList.empty())), mysqlEofSql);
        }
        for (final String oracleEofSql : List.of("SELECT q", "SELECT q'", "SELECT q'[abc", "SELECT nq'{abc", "SELECT nq", "SELECT NQ'")) {
            assertThrows(IllegalStateException.class, () -> MappedSelect.build(oracleDsl, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"),
                    sb -> sb.from("items", SampleItem.class), sb -> new SP(oracleEofSql, ImmutableList.empty())), oracleEofSql);
        }
    }

    @Test
    void mixedPreservesSnowflakeStringsAndQuotedIdentifiers() {
        final Dsl snowflake = dslFor("Snowflake", "9");
        assertMixedExpression(snowflake, "$$ FROM items $$ AS x");
        assertMixedExpression(snowflake, "'it\\'s FROM items' AS note");

        // The DSL validates aliases separately. Supply the already-delimited identifier in the finished SQL.
        final String expression = "id AS \"path\\\"";
        final SP result = MappedSelect.build(snowflake, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                sb -> new SP(sb.build().query().replace("COUNT(*)", expression), ImmutableList.empty()));
        final String mapped = stripSelectFrom(MappedSelect.column(snowflake, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(),
                " FROM items");
        assertEquals("SELECT " + expression + ", " + mapped + " FROM items", result.query());
    }

    @Test
    void mixedPreservesDuckDbAndCockroachDbDollarQuotedLiterals() {
        for (final Dsl dsl : List.of(dslFor("DuckDB", "1"), dslFor("CockroachDB", "25"))) {
            assertMixedExpression(dsl, "$$ FROM items $$ AS x");
            assertMixedExpression(dsl, "$tag$ FROM items $tag$ AS x");
        }
    }

    @Test
    void mixedGatesDollarQuotesByDialect() {
        // Dialects without dollar quoting must leave $price$ and $$ identifiers alone.
        for (final Dsl nonDollarDsl : List.of(dslFor("MySQL", "8"), dslFor("MariaDB", "11"), dslFor("Oracle", "19"), dslFor("Microsoft SQL Server", "16"),
                dslFor("Adaptive Server Enterprise", "16"), dslFor("SQLite", "3"), dslFor("DB2", "11"))) {
            final String expectedCol1 = stripSelectFrom(
                    MappedSelect.column(nonDollarDsl, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(), " FROM items");
            for (final String dollarIdentExpr : List.of("$price$ AS p", "$$ AS d")) {
                final SP result = MappedSelect.build(nonDollarDsl, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                        sb -> new SP(sb.build().query().replace("COUNT(*)", dollarIdentExpr), ImmutableList.empty()));
                assertEquals("SELECT " + dollarIdentExpr + ", " + expectedCol1 + " FROM items", result.query(), dollarIdentExpr);
            }

            final String cteWithDollarIdent = "WITH c AS (SELECT $price$, $$ FROM items) ";
            final SP cteResult = MappedSelect.build(nonDollarDsl, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                    sb -> new SP(cteWithDollarIdent + sb.build().query(), ImmutableList.empty()));
            assertEquals(cteWithDollarIdent + "SELECT COUNT(*), " + expectedCol1 + " FROM items", cteResult.query());
        }

        // H2 supports untagged $$...$$ dollar quotes but treats tagged $tag$ as an unquoted identifier.
        final Dsl h2Dsl = dslFor("H2", "2");
        final String h2Col1 = stripSelectFrom(MappedSelect.column(h2Dsl, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(),
                " FROM items");
        final String h2TaggedIdent = "$tag$ AS t";
        final SP h2TaggedResult = MappedSelect.build(h2Dsl, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                sb -> new SP(sb.build().query().replace("COUNT(*)", h2TaggedIdent), ImmutableList.empty()));
        assertEquals("SELECT " + h2TaggedIdent + ", " + h2Col1 + " FROM items", h2TaggedResult.query());

        final String h2UntaggedQuote = "$$ FROM items $$ AS note";
        final SP h2UntaggedResult = MappedSelect.build(h2Dsl, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                sb -> new SP(sb.build().query().replace("COUNT(*)", h2UntaggedQuote), ImmutableList.empty()));
        assertEquals("SELECT " + h2UntaggedQuote + ", " + h2Col1 + " FROM items", h2UntaggedResult.query());

        // Discriminating check: PostgreSQL still parses $price$ as an unclosed tagged dollar-quoted string.
        final Dsl pgDsl = dslFor("PostgreSQL", "16");
        assertThrows(IllegalStateException.class, () -> MappedSelect.build(pgDsl, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"),
                sb -> sb.from("items", SampleItem.class), sb -> new SP(sb.build().query().replace("COUNT(*)", "$price$ AS p"), ImmutableList.empty())));
    }

    @Test
    void mixedHandlesOracleAlternativeQuoteLiterals() {
        final Dsl oracleDsl = dslFor("Oracle", "19");
        final String oracleCol1 = stripSelectFrom(MappedSelect.column(oracleDsl, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(),
                " FROM items");

        for (final String qExpr : List.of("q'[it's FROM items]' AS note", "Q'(it's FROM items)' AS note", "nq'{it's FROM items}' AS note",
                "NQ'<it's FROM items>' AS note", "q'!it's FROM items!' AS note", "q'[a]b FROM items]' AS note", "q AS a", "nq AS b", "col_q'a' AS c",
                "fn_nq'a' AS d", "q'\uD83D\uDE03it's FROM items\uD83D\uDE03' AS note", "NQ'\uD83D\uDE03it's FROM items\uD83D\uDE03' AS note")) {
            final SP result = MappedSelect.build(oracleDsl, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                    sb -> new SP(sb.build().query().replace("COUNT(*)", qExpr), ImmutableList.empty()));
            assertEquals("SELECT " + qExpr + ", " + oracleCol1 + " FROM items", result.query(), qExpr);
        }

        // CTE on Oracle containing q'[...]' and nq'{...}' hiding ') SELECT'.
        final String oracleCte = "WITH c AS (SELECT q'[it's ) SELECT]' AS a, nq'{) SELECT}' AS b FROM items) ";
        final String oracleCol0 = "Q'(it's FROM items)' AS note";
        final SP cteResult = MappedSelect.build(oracleDsl, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                sb -> new SP(oracleCte + sb.build().query().replace("COUNT(*)", oracleCol0), ImmutableList.empty()));
        assertEquals(oracleCte + "SELECT " + oracleCol0 + ", " + oracleCol1 + " FROM items", cteResult.query());

        // Discriminating check: non-Oracle dialects do not treat q'[...]' as an alternative quote literal.
        final Dsl pgDsl = dslFor("PostgreSQL", "16");
        final String pgCol1 = stripSelectFrom(MappedSelect.column(pgDsl, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(),
                " FROM items");
        final String oracleLiteral = "q'[it's FROM items]' AS note";
        final SP pgResult = MappedSelect.build(pgDsl, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                sb -> new SP(sb.build().query().replace("COUNT(*)", oracleLiteral), ImmutableList.empty()));
        assertNotEquals("SELECT " + oracleLiteral + ", " + pgCol1 + " FROM items", pgResult.query());
    }

    @Table(name = "h2_array_row")
    public static class H2ArrayRow {
        @Id
        public int id;
    }

    public interface H2ArrayDao extends CrudDao<H2ArrayRow, Integer, H2ArrayDao> {
    }

    private static DataSource mockProductDataSource(final String productName, final AtomicReference<String> preparedSql) throws SQLException {
        final DataSource ds = mock(DataSource.class);
        final Connection conn = mock(Connection.class);
        final DatabaseMetaData dbmd = mock(DatabaseMetaData.class);
        final PreparedStatement ps = mock(PreparedStatement.class);
        final ResultSet rs = mock(ResultSet.class);
        final ResultSetMetaData rsmd = mock(ResultSetMetaData.class);
        when(ds.getConnection()).thenReturn(conn);
        when(conn.getMetaData()).thenReturn(dbmd);
        when(dbmd.getDatabaseProductName()).thenReturn(productName);
        when(conn.prepareStatement(anyString())).thenAnswer(inv -> {
            preparedSql.set(inv.getArgument(0));
            return ps;
        });
        when(ps.executeQuery()).thenReturn(rs);
        when(rs.getMetaData()).thenReturn(rsmd);
        when(rsmd.getColumnCount()).thenReturn(1);
        when(rsmd.getColumnLabel(1)).thenReturn("id");
        when(rs.next()).thenReturn(false);
        return ds;
    }

    @Test
    void h2DaoPaginateAndMappedSelectUseDialectDollarQuoteModeInArraySubscript() throws SQLException {
        final Condition unicodeWhitespaceDollarCond = Filters.expr("arr[CASE WHEN $\u00A0$ = ']' THEN 2 ELSE 1 END] >= 10 ORDER BY id");
        final Condition taggedDollarCond = Filters.expr("arr[CASE WHEN $tag$ = ']' THEN 2 ELSE 1 END] >= 10 ORDER BY id");

        final AtomicReference<String> h2SqlCaptured = new AtomicReference<>();
        final H2ArrayDao h2Dao = JdbcUtil.createDao(H2ArrayDao.class, mockProductDataSource("H2", h2SqlCaptured));
        try (com.landawn.abacus.util.stream.Stream<Dataset> pages = h2Dao.paginate(List.of("id"), unicodeWhitespaceDollarCond, 10, (q, prev) -> {
        })) {
            assertFalse(pages.iterator().hasNext());
        }
        assertNotNull(h2SqlCaptured.get());
        assertTrue(h2SqlCaptured.get().contains("ORDER BY id"), h2SqlCaptured.get());

        h2SqlCaptured.set(null);
        try (com.landawn.abacus.util.stream.Stream<Dataset> pages = h2Dao.paginate(List.of("id"), taggedDollarCond, 10, (q, prev) -> {
        })) {
            assertFalse(pages.iterator().hasNext());
        }
        assertNotNull(h2SqlCaptured.get());
        assertTrue(h2SqlCaptured.get().contains("ORDER BY id"), h2SqlCaptured.get());

        final H2ArrayDao pgDao = JdbcUtil.createDao(H2ArrayDao.class, mockProductDataSource("PostgreSQL", new AtomicReference<>()));
        assertThrows(IllegalArgumentException.class, () -> pgDao.paginate(List.of("id"), taggedDollarCond, 10, (q, prev) -> {
        }));

        final SqlDialect h2Dialect = SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of("H2", "2")).build();
        final var sp = MappedSelect.build(Dsl.forDialect(h2Dialect), ParserUtil.getBeanInfo(H2ArrayRow.class),
                List.of("arr[$a\u00A0$b + CASE WHEN ']' = '' THEN 0 ELSE 1 END]", "ID"), b -> b.from("h2_array_row"), b -> b.build());
        assertTrue(sp.query().contains("FROM h2_array_row"));
    }

    @Test
    void mixedHandlesNullSqlDialectFromDsl() {
        final Dsl nullDialectDsl = Mockito.mock(Dsl.class, org.mockito.AdditionalAnswers.delegatesTo(PSC));
        when(nullDialectDsl.sqlDialect()).thenReturn(null);
        final String mapped = stripSelectFrom(MappedSelect.column(PSC, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(), " FROM items");

        final SP result = MappedSelect.build(nullDialectDsl, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                SqlBuilder::build);

        assertEquals("SELECT COUNT(*), " + mapped + " FROM items", result.query());
    }

    @Test
    void mixedVerifiesDirectColumnAndLabelUniquenessAndBoundaries() {
        final String mapped = stripSelectFrom(MappedSelect.column(PSC, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(), " FROM items");

        // Direct expression containing '$' repeated earlier in a CTE or later in WHERE must trigger full verification.
        final String directExpr = "col$a";
        final AtomicInteger cteCalls = new AtomicInteger();
        final SP cteResult = MappedSelect.build(PSC, ITEM_BEAN, List.of(directExpr, "OWNERCODE"), sb -> {
            cteCalls.incrementAndGet();
            return sb.from("items", SampleItem.class);
        }, sb -> new SP("WITH c AS (SELECT col$a FROM items) " + sb.build().query(), ImmutableList.empty()));
        assertEquals("WITH c AS (SELECT col$a FROM items) SELECT col$a, " + mapped + " FROM items", cteResult.query());
        assertEquals(4, cteCalls.get());

        final AtomicInteger trailingCalls = new AtomicInteger();
        final SP trailingResult = MappedSelect.build(PSC, ITEM_BEAN, List.of(directExpr, "OWNERCODE"), sb -> {
            trailingCalls.incrementAndGet();
            return sb.from("items", SampleItem.class);
        }, sb -> new SP(sb.build().query() + " WHERE col$a = 1", ImmutableList.empty()));
        assertEquals("SELECT col$a, " + mapped + " FROM items WHERE col$a = 1", trailingResult.query());
        assertEquals(4, trailingCalls.get());

        // Short backtick-quoted alias avoids re-rendering when unique; short label exercises matchesKeyword length bound.
        final AtomicInteger backtickCalls = new AtomicInteger();
        final SP backtickResult = MappedSelect.build(PSC, ITEM_BEAN, List.of("a$b", "OWNERCODE"), sb -> {
            backtickCalls.incrementAndGet();
            return sb.from("items", SampleItem.class);
        }, sb -> new SP("SELECT a$b AS `a$b` FROM items", ImmutableList.empty()));
        assertEquals("SELECT a$b AS `a$b`, " + mapped + " FROM items", backtickResult.query());
        assertEquals(3, backtickCalls.get());

        // Non-breaking space (U+00A0: isSpaceChar=true, isWhitespace=false) is stripped when matching the builder label.
        final String nbspExpr = "\u00A0JSON_EXTRACT(doc, '$.b')\u00A0";
        final String renderedNbsp = stripSelectFrom(PSC.select(nbspExpr).from("items", SampleItem.class).build().query(), " FROM items");
        final SP nbspResult = MappedSelect.build(PSC, ITEM_BEAN, List.of(nbspExpr, "OWNERCODE"), sb -> sb.from("items", SampleItem.class), SqlBuilder::build);
        assertEquals("SELECT " + renderedNbsp + ", " + mapped + " FROM items", nbspResult.query());

        // Stripped label repeated in a CTE and later subquery forces full verification.
        final String paddedExpr = "  JSON_EXTRACT(doc, '$.a')  ";
        final String renderedPadded = stripSelectFrom(PSC.select(paddedExpr).from("items", SampleItem.class).build().query(), " FROM items");
        final AtomicInteger paddedCalls = new AtomicInteger();
        final SP paddedCteResult = MappedSelect.build(PSC, ITEM_BEAN, List.of(paddedExpr, "OWNERCODE"), sb -> {
            paddedCalls.incrementAndGet();
            return sb.from("items", SampleItem.class);
        }, sb -> new SP("WITH c AS (SELECT " + renderedPadded + " FROM items) " + sb.build().query(), ImmutableList.empty()));
        assertEquals("WITH c AS (SELECT " + renderedPadded + " FROM items) SELECT " + renderedPadded + ", " + mapped + " FROM items", paddedCteResult.query());
        assertEquals(4, paddedCalls.get());

        // Identical alias occurring later in a subquery also forces full verification.
        final String expr = "JSON_EXTRACT(doc, '$.a')";
        final String renderedExpr = stripSelectFrom(PSC.select(expr).from("items", SampleItem.class).build().query(), " FROM items");
        final String trailingSubquery = " WHERE EXISTS (SELECT " + renderedExpr + " FROM items)";
        final AtomicInteger laterLabelCalls = new AtomicInteger();
        final SP laterLabelResult = MappedSelect.build(PSC, ITEM_BEAN, List.of(expr, "OWNERCODE"), sb -> {
            laterLabelCalls.incrementAndGet();
            return sb.from("items", SampleItem.class);
        }, sb -> new SP(sb.build().query() + trailingSubquery, ImmutableList.empty()));
        assertEquals("SELECT " + renderedExpr + ", " + mapped + " FROM items" + trailingSubquery, laterLabelResult.query());
        assertEquals(4, laterLabelCalls.get());

        // Overlong firstName against a short finished SQL exercises start <= 0 in endsWithFirstColumn and endsWithLabel.
        assertThrows(IllegalStateException.class, () -> MappedSelect.build(PSC, ITEM_BEAN, List.of("very_long_expression_with_$x", "OWNERCODE"),
                sb -> sb.from("items", SampleItem.class), sb -> new SP("SELECT \"a\" FROM items", ImmutableList.empty())));

        // Empty rendered first column exercises length <= 0 in followsProjection.
        final SqlBuilder emptyFirst = Mockito.mock(SqlBuilder.class);
        when(emptyFirst.build()).thenReturn(new SP("SELECT 1 FROM items", ImmutableList.empty()),
                new SP("SELECT " + mapped + " FROM items", ImmutableList.empty()), new SP("SELECT  FROM items", ImmutableList.empty()));
        assertThrows(IllegalStateException.class, () -> MappedSelect.build(PSC, ITEM_BEAN, List.of("a$b", "OWNERCODE"), sb -> emptyFirst,
                sb -> new SP("SELECT 1 FROM items", ImmutableList.empty())));
    }

    @ParameterizedTest
    @ValueSource(strings = { "DISTINCTROW JSON_EXTRACT(doc, '$.a')", "ALL JSON_EXTRACT(doc, '$.a')" })
    void leadingQuantifiersDistinctRowAndAllRequireFullVerification(final String expression) {
        final String mapped = stripSelectFrom(MappedSelect.column(PSC, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(), " FROM items");
        final AtomicInteger fromCalls = new AtomicInteger();
        final SP result = MappedSelect.build(PSC, ITEM_BEAN, List.of(expression, "OWNERCODE"), sb -> {
            fromCalls.incrementAndGet();
            return sb.from("items", SampleItem.class);
        }, SqlBuilder::build);

        assertEquals(PSC.select(expression).from("items", SampleItem.class).build().query().replace(" FROM items", ", " + mapped + " FROM items"),
                result.query());
        assertEquals(4, fromCalls.get());
    }

    @Test
    void mixedHandlesLowercaseOracleQQuoteWithoutBracketsAndScannerEdgeCases() {
        final String mapped = stripSelectFrom(MappedSelect.column(PSC, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(), " FROM items");

        // Oracle q'!...!' has no '[', '$', or backslash escapes, so it specifically hits expression.contains("q'").
        final String qBangExpr = "q'!a' FROM items 'b!' AS note";
        final SP qBangResult = MappedSelect.build(PSC, ITEM_BEAN, List.of(qBangExpr, "OWNERCODE"), sb -> sb.from("items", SampleItem.class), SqlBuilder::build);
        assertEquals("SELECT " + qBangExpr + ", " + mapped + " FROM items", qBangResult.query());

        // "NOT DISTINCT" without a preceding "IS", and a single-token "DISTINCT" (secondLastToken == -1), are not IS [NOT] DISTINCT FROM comparisons.
        final SP notDistinctResult = MappedSelect.build(PSC, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                sb -> new SP("SELECT x NOT DISTINCT FROM items", ImmutableList.empty()));
        assertEquals("SELECT x NOT DISTINCT, " + mapped + " FROM items", notDistinctResult.query());

        final SP bareDistinctResult = MappedSelect.build(PSC, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                sb -> new SP("SELECT DISTINCT FROM items", ImmutableList.empty()));
        assertEquals("SELECT DISTINCT, " + mapped + " FROM items", bareDistinctResult.query());

        // Unmatched ')' at depth 0 does not underflow parenthesis depth.
        final SP extraCloseParen = MappedSelect.build(PSC, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                sb -> new SP("SELECT 1) FROM items", ImmutableList.empty()));
        assertEquals("SELECT 1), " + mapped + " FROM items", extraCloseParen.query());

        // SELECT inside a top-level array bracket after WITH (depth == 0, arrayDepth > 0) is not treated as the outer SELECT.
        final Dsl pg = dslFor("PostgreSQL", "16");
        final String pgMapped = stripSelectFrom(MappedSelect.column(pg, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(), " FROM items");
        final SP arrayAfterWith = MappedSelect.build(pg, ITEM_BEAN, List.of("COUNT(*)", "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                sb -> new SP("WITH [SELECT] SELECT COUNT(*) FROM items", ImmutableList.empty()));
        assertEquals("WITH [SELECT] SELECT COUNT(*), " + pgMapped + " FROM items", arrayAfterWith.query());
    }

    private static void assertMixedWithPredicate(final Dsl dsl, final String expression, final String rendered) {
        final String mapped = stripSelectFrom(MappedSelect.column(dsl, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(), " FROM items");
        final String predicate = " WHERE note = ' FROM items '";
        final SP result = MappedSelect.build(dsl, ITEM_BEAN, List.of(expression, "OWNERCODE"), sb -> sb.from("items", SampleItem.class),
                sb -> new SP(sb.build().query() + predicate, ImmutableList.empty()));
        assertEquals("SELECT " + rendered + ", " + mapped + " FROM items" + predicate, result.query());
    }

    private static void assertMixedExpression(final Dsl dsl, final String expression) {
        final String mapped = stripSelectFrom(MappedSelect.column(dsl, ITEM_BEAN, "OWNERCODE").from("items", SampleItem.class).build().query(), " FROM items");
        final SP result = MappedSelect.build(dsl, ITEM_BEAN, List.of(expression, "OWNERCODE"), sb -> sb.from("items", SampleItem.class), SqlBuilder::build);
        assertEquals("SELECT " + expression + ", " + mapped + " FROM items", result.query(), dsl.sqlDialect().productInfo().name());
    }

    private static Dsl dslFor(final String productName, final String version) {
        return Dsl.forDialect(PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of(productName, version)).build());
    }

    private static String stripSelectFrom(final String sql, final String fromClause) {
        assertTrue(sql.startsWith("SELECT ") && sql.endsWith(fromClause), sql);
        return sql.substring("SELECT ".length(), sql.length() - fromClause.length());
    }
}
