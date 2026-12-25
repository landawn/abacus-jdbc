package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;
import java.sql.Statement;
import java.util.LinkedList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.jdbc.DaoImplReadOperationsTestSupport.RecordDao;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.Filters;
import com.landawn.abacus.query.condition.AbstractIn;
import com.landawn.abacus.query.condition.All;
import com.landawn.abacus.query.condition.Any;
import com.landawn.abacus.query.condition.Binary;
import com.landawn.abacus.query.condition.Cell;
import com.landawn.abacus.query.condition.ComposableCondition;
import com.landawn.abacus.query.condition.Condition;
import com.landawn.abacus.query.condition.Criteria;
import com.landawn.abacus.query.condition.GroupBy;
import com.landawn.abacus.query.condition.Having;
import com.landawn.abacus.query.condition.Junction;
import com.landawn.abacus.query.condition.Not;
import com.landawn.abacus.query.condition.On;
import com.landawn.abacus.query.condition.Operator;
import com.landawn.abacus.query.condition.OrderBy;
import com.landawn.abacus.query.condition.Some;
import com.landawn.abacus.query.condition.SqlExpression;
import com.landawn.abacus.query.condition.SubQuery;
import com.landawn.abacus.query.condition.Where;
import com.landawn.abacus.util.ImmutableList;

@Tag("2025")
class DaoConditionsTest {
    // Isolate the tree walk from database syntax. The integration tests exercise real dialects.
    private static final DaoConditions ADAPTER = new DaoConditions(false) {
        @Override
        String normalize(final String sql, final boolean column) {
            return column ? sql.replace("old_column", "new_column") : sql.replace("old_expr", "new_expr");
        }
    };

    private static RecordDao createRecords(final JdbcDataSource source, final Statement statement) throws SQLException {
        statement.execute("CREATE TABLE coverage_record (id BIGINT PRIMARY KEY, name VARCHAR(32), score INT)");
        statement.execute("INSERT INTO coverage_record (id) VALUES (1), (2)");
        return JdbcUtil.createDao(RecordDao.class, source);
    }

    @Tag("integration")
    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void sharedPredicatesAreReadOncePerStatement(final boolean dynamicGroup) throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:shared_" + UUID.randomUUID());
        try (var connection = source.getConnection();
             var statement = connection.createStatement()) {
            final RecordDao dao = createRecords(source, statement);
            final AtomicInteger calls = new AtomicInteger();
            final ComposableCondition dynamic = dynamicGroup ? new Junction(Operator.OR) {
                @Override
                public ImmutableList<Condition> conditions() {
                    return ImmutableList.of(Filters.eq("id", (long) calls.incrementAndGet()));
                }
            } : changingId(calls);
            final Condition shared = Filters.or(dynamic, dynamic);
            // XOR expands to two branches that reuse the same operand.
            final Condition exclusive = dynamic.xor(Filters.eq("id", 1L));
            calls.set(0); // The dependency may check an operand when constructing its parent.
            try (var query = dao.prepareNamedQuery(List.of("id"), shared)) {
                assertEquals(List.of(1L), query.list(Long.class));
            }
            assertEquals(1, calls.get());
            assertEquals(2L, dao.findOnlyOne(shared).get().getId());
            assertEquals(2, calls.get());
            calls.set(0);
            assertEquals(0, dao.count(exclusive));
            assertEquals(1, calls.get());
            calls.set(0);
            try (var rows = dao.stream(List.of("id"), shared, row -> row.getLong(1))) {
                assertEquals(List.of(1L), rows.toList());
            }
            assertEquals(1, calls.get());
        }
    }

    @Tag("integration")
    @ParameterizedTest
    @EnumSource(value = Operator.class, names = { "AND", "OR" })
    void sharedEmptyGroupsKeepTheirBooleanIdentity(final Operator operator) throws SQLException {
        final JdbcDataSource source = new JdbcDataSource();
        source.setURL("jdbc:h2:mem:empty_groups_" + UUID.randomUUID());
        try (var connection = source.getConnection();
             var statement = connection.createStatement()) {
            final RecordDao dao = createRecords(source, statement);
            final AtomicInteger reads = new AtomicInteger();
            final Junction optional = new Junction(operator) {
                @Override
                public ImmutableList<Condition> conditions() {
                    return reads.incrementAndGet() == 1 ? ImmutableList.empty() : ImmutableList.of(Filters.eq("id", 1L));
                }
            };
            // A second read would restrict AND to conflicting IDs or widen OR to both rows.
            final Condition predicate = new Junction(operator, optional, new Junction(operator), Filters.eq("id", 2L), optional);
            final Condition negated = Filters.not(optional);
            reads.set(0);
            try (var query = dao.prepareNamedQuery(List.of("id"), predicate)) {
                assertEquals(List.of(2L), query.list(Long.class));
            }
            assertEquals(1, reads.get());
            reads.set(0);
            assertEquals(operator == Operator.AND ? 2 : 0, dao.count(optional));
            assertEquals(1, reads.get());
            reads.set(0);
            assertEquals(operator == Operator.AND ? 0 : 2, dao.count(negated));
            assertEquals(1, reads.get());
        }
    }

    private static SqlExpression changingId(final AtomicInteger calls) {
        return new SqlExpression("id = 1") {
            @Override
            public String literal() {
                return "id = " + calls.incrementAndGet();
            }
        };
    }

    @Test
    void distinctPredicatesWithEqualTextAreReadIndependently() {
        final AtomicInteger calls = new AtomicInteger();
        final Condition original = Filters.or(changingId(calls), changingId(calls));
        calls.set(0);
        final Junction result = assertInstanceOf(Junction.class, ADAPTER.adapt(original));
        assertEquals(List.of(Filters.expr("id = 1"), Filters.expr("id = 2")), result.conditions());
        assertEquals(2, calls.get());
    }

    @Test
    void smallJunctionsPreserveEmptyGroupsOuterRolesAndSiblingIdentity() {
        final Junction empty = new Junction(Operator.OR);
        assertSame(empty, ADAPTER.adapt(empty));

        final var literal = Filters.expr("old_expr > 1");
        final Junction single = new Junction(Operator.OR, literal);
        assertSame(single, ADAPTER.adapt(single, true));
        assertEquals(List.of(Filters.expr("new_expr > 1")), assertInstanceOf(Junction.class, ADAPTER.adapt(single)).conditions());

        final Condition bound = Filters.eq("id", 2L);
        final Junction pair = new Junction(Operator.AND, bound, literal);
        final Junction adjusted = assertInstanceOf(Junction.class, ADAPTER.adapt(pair, true));
        assertSame(bound, adjusted.conditions().get(0));
        assertEquals(Filters.expr("new_expr > 1"), adjusted.conditions().get(1));
        assertEquals(List.of(2L), adjusted.parameters());
        assertSame(literal, pair.conditions().get(1));
        assertSame(adjusted, ADAPTER.adapt(adjusted));
    }

    @Test
    void aFlatJunctionScansAnUnchangedLiteralOnlyOnce() {
        final AtomicInteger visits = new AtomicInteger();
        final DaoConditions adapter = new DaoConditions(false) {
            @Override
            String normalize(final String sql, final boolean column) {
                visits.incrementAndGet();
                return sql;
            }
        };
        final Condition expression = Filters.expr("id = 2");
        final Condition original = Filters.or(expression, expression);
        assertSame(original, adapter.adapt(original));
        assertEquals(1, visits.get());
        assertSame(expression, adapter.adapt(expression));
        assertEquals(2, visits.get());
    }

    @Test
    void customJunctionOperatorIsCapturedBeforeItsChildren() {
        final AtomicInteger reads = new AtomicInteger();
        final Junction custom = new Junction(Operator.OR) {
            @Override
            public Operator operator() {
                return reads.get() == 0 ? Operator.OR : Operator.AND;
            }

            @Override
            public ImmutableList<Condition> conditions() {
                reads.incrementAndGet();
                return ImmutableList.of(Filters.eq("id", 1L), Filters.eq("id", 2L));
            }
        };
        final Junction adjusted = assertInstanceOf(Junction.class, ADAPTER.adapt(custom));
        assertEquals(Operator.OR, adjusted.operator());
        assertEquals(1, reads.get());
    }

    @Test
    void ordinaryPredicatesAndCustomNegationsPreserveTheirIdentity() {
        final Condition ordinary = Filters.eq("id", 1L);
        final Not custom = new Not(ordinary) {
            @Override
            public Condition condition() {
                throw new AssertionError("A custom negation owns its operand");
            }
        };
        assertSame(ordinary, ADAPTER.adapt(ordinary));
        assertSame(custom, ADAPTER.adapt(custom));
        final Condition original = Filters.or(ordinary, Filters.lt("score", 5));
        assertSame(original, ADAPTER.adapt(original));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void sharedBranchesAreNormalizedOnceAndKeepEveryBinding(final boolean rewrite) {
        final AtomicInteger visits = new AtomicInteger();
        final DaoConditions adapter = new DaoConditions(false) {
            @Override
            String normalize(final String sql, final boolean column) {
                if (!column) {
                    visits.incrementAndGet();
                }
                return rewrite ? sql.replace("old_expr", "new_expr") : sql;
            }
        };
        Condition original = Filters.and(Filters.expr("old_expr"), Filters.eq("id", 7L));
        for (int depth = 0; depth < 8; depth++) {
            original = Filters.or(original, original);
        }
        final Condition result = adapter.adapt(original);
        assertEquals(1, visits.get());
        assertEquals(256, result.parameters().size());
        if (rewrite) {
            assertNotSame(original, result);
            final Junction first = assertInstanceOf(Junction.class, result);
            assertSame(first.conditions().get(0), first.conditions().get(1));
        } else {
            assertSame(original, result);
        }
        adapter.adapt(original);
        assertEquals(2, visits.get());
    }

    @Test
    void reservedOuterLiteralDoesNotAffectAReusedHavingPredicate() {
        final Condition shared = new Junction(Operator.AND, Filters.expr("old_expr > 1"));
        final Criteria original = Criteria.builder().where(shared).having(shared).build();
        final Criteria adapted = assertInstanceOf(Criteria.class, ADAPTER.adapt(original, true));
        assertSame(original.where(), adapted.where());
        assertTrue(adapted.having().toString().contains("new_expr > 1"));
        assertTrue(ADAPTER.adapt(Filters.not(shared), true).toString().contains("new_expr > 1"));
    }

    @Test
    void deepLogicalExpressionsKeepTheirStructureAndNormalizeTheLeaf() {
        Condition original = Filters.expr("old_expr");
        for (int depth = 0; depth < 2048; depth++) {
            original = new Junction(Operator.AND, new Not(original));
        }
        Condition adapted = ADAPTER.adapt(original);
        assertSame(adapted, ADAPTER.adapt(adapted));
        for (int depth = 0; depth < 2048; depth++) {
            final Junction junction = assertInstanceOf(Junction.class, adapted);
            assertEquals(Operator.AND, junction.operator());
            adapted = assertInstanceOf(Not.class, junction.conditions().get(0)).condition();
        }
        assertEquals(Filters.expr("new_expr"), adapted);
    }

    @Test
    void aCustomWhereCannotContainItselfDirectlyOrThroughAJunction() {
        final Where recursive = new Where(Filters.eq("id", 1L)) {
            @Override
            public Condition condition() {
                return this;
            }
        };
        final Junction cycle = new Junction(Operator.AND) {
            @Override
            public ImmutableList<Condition> conditions() {
                return ImmutableList.of(recursive);
            }
        };
        assertThrows(IllegalArgumentException.class, () -> ADAPTER.adapt(recursive));
        assertThrows(IllegalArgumentException.class, () -> ADAPTER.adapt(cycle));
    }

    @ParameterizedTest
    @EnumSource(value = Operator.class, names = { "ON", "USING", "ALL", "ANY", "SOME" })
    void invalidPredicateRolesAreRejectedBeforeVisitingTheirOperands(final Operator operator) {
        final Condition bound = Filters.eq("id", 1L);
        final SubQuery query = new SubQuery("events", "id", bound);
        final Condition invalid = switch (operator) {
            case ON -> Filters.on(bound);
            case USING -> Filters.using("id");
            case ALL -> Filters.all(query);
            case ANY -> Filters.any(query);
            case SOME -> Filters.some(query);
            default -> throw new AssertionError(operator);
        };
        final Junction group = new Junction(Operator.OR) {
            @Override
            public ImmutableList<Condition> conditions() {
                return ImmutableList.of(invalid);
            }
        };
        final Where where = new Where(bound) {
            @Override
            public Condition condition() {
                return invalid;
            }
        };
        final DaoConditions adapter = new DaoConditions(false) {
            @Override
            String normalize(final String sql, final boolean column) {
                throw new AssertionError("Unexpected traversal into " + operator);
            }
        };
        assertThrows(IllegalArgumentException.class, () -> adapter.adapt(group));
        assertThrows(IllegalArgumentException.class, () -> adapter.adapt(where));
    }

    @ParameterizedTest
    @EnumSource(value = Operator.class, names = { "EXISTS", "IN", "EQUAL", "WHERE" })
    void aSubqueryCannotReenterAnEnclosingPredicate(final Operator operator) {
        final Condition initial = Filters.eq("id", 1L);
        class Link {
            Condition child;
            int reads;

            Condition get() {
                // Allow validation at construction, then bound a regression before it overflows the stack.
                if (child == null) {
                    return initial;
                }
                assertEquals(1, ++reads);
                return child;
            }
        }
        final Link link = new Link();
        final Condition outer = operator == Operator.WHERE ? new Where(initial) {
            @Override
            public Condition condition() {
                return link.get();
            }
        } : new Junction(Operator.OR) {
            @Override
            public ImmutableList<Condition> conditions() {
                return ImmutableList.of(link.get());
            }
        };
        final SubQuery query = new SubQuery("events", "id", outer);
        link.child = switch (operator) {
            case IN -> Filters.in("id", query);
            case EQUAL -> Filters.eq("id", query);
            default -> Filters.exists(query);
        };
        assertThrows(IllegalArgumentException.class, () -> ADAPTER.adapt(outer));
        assertEquals(1, link.reads);

        // The failure must not leave this object marked as active on the reusable adapter.
        link.child = null;
        assertEquals(List.of(1L), ADAPTER.adapt(outer).parameters());
    }

    @Test
    void aCompletedPredicateMayBeReusedInASubquery() {
        final AtomicInteger reads = new AtomicInteger();
        final Junction shared = new Junction(Operator.AND) {
            @Override
            public ImmutableList<Condition> conditions() {
                return ImmutableList.of(Filters.eq("id", (long) reads.incrementAndGet()));
            }
        };
        final SubQuery query = new SubQuery("events", "id", shared);
        final Condition original = Filters.or(shared, Filters.in("id", query));
        reads.set(0);
        final Condition result = ADAPTER.adapt(original);
        assertEquals(List.of(1L, 2L), result.parameters());
        assertEquals(2, reads.get());
        assertSame(result, ADAPTER.adapt(result));
    }

    @ParameterizedTest
    @NullSource
    @EnumSource(Operator.class)
    void snapshotChecksTheSameExpressionRolesAsTheBuilder(final Operator supplied) {
        final SqlExpression expression = new SqlExpression("old_expr > 1") {
            @Override
            public Operator operator() {
                return supplied;
            }
        };
        // Cover every operator, including any newly added by the query library.
        try {
            Filters.where(expression);
        } catch (final IllegalArgumentException invalidRole) {
            assertThrows(IllegalArgumentException.class, () -> ADAPTER.adapt(expression));
            assertThrows(IllegalArgumentException.class, () -> ADAPTER.adapt(expression, true));
            return;
        }
        assertEquals(Filters.expr("new_expr > 1"), ADAPTER.adapt(expression));
        assertEquals(Filters.expr("old_expr > 1"), ADAPTER.adapt(expression, true));
    }

    @Test
    void expressionWithARegularOperatorIsCapturedOnceBeforeNormalizing() {
        final AtomicInteger operatorCalls = new AtomicInteger();
        final AtomicInteger literalCalls = new AtomicInteger();
        final SqlExpression expression = new SqlExpression("old_expr > 1") {
            @Override
            public Operator operator() {
                return operatorCalls.getAndIncrement() == 0 ? Operator.EQUAL : Operator.ON;
            }

            @Override
            public String literal() {
                assertEquals(1, operatorCalls.get());
                return literalCalls.getAndIncrement() == 0 ? super.literal() : "changed";
            }
        };
        assertEquals(Filters.expr("new_expr > 1"), ADAPTER.adapt(expression));
        assertEquals(1, operatorCalls.get());
        assertEquals(1, literalCalls.get());
    }

    @Test
    void invalidAccessorsFailBeforeNormalizingOrDroppingAFilter() {
        final Where mislabelled = new Where(Filters.eq("id", 1L)) {
            @Override
            public Operator operator() {
                return Operator.ORDER_BY;
            }
        };
        final SqlExpression missing = new SqlExpression("id = 1") {
            @Override
            public String literal() {
                return null;
            }
        };
        assertThrows(IllegalArgumentException.class, () -> ADAPTER.adapt(mislabelled, true));
        assertThrows(IllegalArgumentException.class, () -> ADAPTER.adapt(missing));
    }

    @Test
    void customJunctionCapturesItsChildrenBeforeReadingTheirExpressions() {
        final List<Condition> children = new LinkedList<>();
        final Condition firstId = Filters.eq("id", 1L);
        final Condition nextId = Filters.eq("id", 2L);
        children.add(new SqlExpression("enabled = 1") {
            @Override
            public String literal() {
                // A child can update the live list returned by its parent for the next statement.
                children.set(1, nextId);
                return "enabled = 1";
            }
        });
        children.add(firstId);
        final Junction group = new Junction(Operator.AND) {
            @Override
            public ImmutableList<Condition> conditions() {
                return ImmutableList.wrap(children);
            }
        };

        final Junction first = assertInstanceOf(Junction.class, ADAPTER.adapt(group));
        assertSame(firstId, first.conditions().get(1));
        assertEquals(List.of(1L), first.parameters());
        assertEquals(List.of(2L), ADAPTER.adapt(group).parameters());
    }

    @Test
    void aCustomJunctionCannotBeItsOwnDescendant() {
        final Junction cycle = new Junction(Operator.AND) {
            @Override
            public ImmutableList<Condition> conditions() {
                return ImmutableList.of(this);
            }
        };
        assertThrows(IllegalArgumentException.class, () -> ADAPTER.adapt(cycle));
        final Junction outer = new Junction(Operator.OR) {
            @Override
            public ImmutableList<Condition> conditions() {
                return ImmutableList.of(Filters.eq("id", 1L), cycle);
            }
        };
        assertThrows(IllegalArgumentException.class, () -> ADAPTER.adapt(outer));
    }

    @ParameterizedTest
    @ValueSource(booleans = { false, true })
    void invalidCustomJunctionOperandsAreRejected(final boolean nullList) {
        final Junction invalid = new Junction(Operator.OR) {
            @Override
            public ImmutableList<Condition> conditions() {
                return nullList ? null : ImmutableList.of((Condition) null);
            }
        };
        assertThrows(IllegalArgumentException.class, () -> ADAPTER.adapt(invalid));
    }

    @Test
    void unchangedTreeAndUnaffectedSiblingsAreReused() {
        final Object value = new Object();
        final Condition bound = Filters.eq("id", value);
        final Condition unchanged = Filters.or(bound, Filters.between("age", 1, 5), Filters.in("name", List.of("old_expr", "old_column")));
        final Criteria original = Criteria.builder().distinct().where(unchanged).groupBy("id").having("COUNT(*) > 1").orderBy("id").limit(10).build();
        assertSame(original, ADAPTER.adapt(original));

        final Condition changed = Filters.and(unchanged, Filters.eq("old_column", Filters.expr("old_expr")));
        final Junction result = assertInstanceOf(Junction.class, ADAPTER.adapt(changed));
        assertSame(unchanged, result.conditions().get(0));
        assertSame(value, result.parameters().get(0));
        assertEquals(changed.parameters(), result.parameters());
        assertEquals("new_column = new_expr", result.conditions().get(1).toString());
        assertTrue(changed.toString().contains("old_column = old_expr"));
    }

    @Test
    void scalarCollectionsStayBoundAndTupleRowsKeepTheirShape() {
        final List<Object> scalar = List.of(Filters.expr("old_expr"), 9);
        final Binary eq = Filters.eq("old_column", scalar);
        final Binary changed = assertInstanceOf(Binary.class, ADAPTER.adapt(eq));
        assertSame(scalar, changed.propValue());
        assertSame(scalar, changed.parameters().get(0));

        final var tuple = Filters.in(List.of("old_column"), List.of(List.of(1), List.of(Filters.expr("old_expr")), List.of(3)));
        final AbstractIn rows = assertInstanceOf(AbstractIn.class, ADAPTER.adapt(tuple));
        assertTrue(rows.usesRowValueConstructor());
        assertEquals(List.of("new_column"), rows.propNames());
        assertEquals(List.of(1, 3), rows.parameters());
        assertEquals(List.of(Filters.expr("new_expr")), rows.values().get(1));
        assertSame(rows, ADAPTER.adapt(rows));
    }

    @Test
    void reservedWhereLeavesOtherClausesAvailableForAdaptation() {
        final Criteria original = Criteria.builder()
                .distinct()
                .where("old_expr = 1")
                .groupBy(Filters.expr("old_expr"))
                .having("COUNT(old_expr) > 1")
                .orderBy(Filters.expr("old_expr DESC"))
                .limit(3)
                .build();
        final Criteria adjusted = assertInstanceOf(Criteria.class, ADAPTER.adapt(original, true));
        assertSame(original.where(), adjusted.where());
        assertSame(original.limit(), adjusted.limit());
        assertEquals(original.selectModifier(), adjusted.selectModifier());
        assertEquals("GROUP BY new_expr", adjusted.groupBy().toString());
        assertEquals("HAVING COUNT(new_expr) > 1", adjusted.having().toString());
        assertEquals("ORDER BY new_expr DESC", adjusted.orderBy().toString());
        assertSame(adjusted, ADAPTER.adapt(adjusted, true));
        assertFalse(ADAPTER.adapt(original).toString().contains("old_expr"));
    }

    @Test
    void rawSubqueriesKeepSqlAndBindings() {
        final SubQuery raw = new SubQuery("SELECT old_column FROM t WHERE old_expr = ?", List.of(9L));
        assertSame(raw, ADAPTER.adapt(raw));
        final var condition = Filters.in("id", raw);
        assertSame(condition, ADAPTER.adapt(condition));
        final var changed = ADAPTER.adapt(Filters.in("old_column", raw));
        assertEquals(List.of(9L), changed.parameters());
        assertEquals(Filters.in("new_column", raw), changed);
    }

    @Test
    @SuppressWarnings("deprecation")
    void namedPreparationOnlyCopiesChangedRawSubQueriesAndRetainsTheirOrigin() {
        final DaoConditions named = new DaoConditions(true) {
            @Override
            String normalize(final String sql, final boolean column) {
                assertFalse(column);
                return sql.replace("old_expr", "new_expr");
            }
        };
        final SubQuery original = new SubQuery("events", "SELECT id FROM events WHERE old_expr");
        final SubQuery adjusted = assertInstanceOf(SubQuery.class, named.adapt(original));
        assertEquals("events", adjusted.entityName());
        assertEquals("SELECT id FROM events WHERE new_expr", adjusted.rawSql());
        assertEquals("SELECT id FROM events WHERE old_expr", original.rawSql());
        assertSame(adjusted, named.adapt(adjusted));
        final SubQuery raw = new SubQuery("SELECT old_expr FROM events WHERE n > ? AND id = ?", List.of(2, 3L));
        final SubQuery result = assertInstanceOf(SubQuery.class, named.adapt(raw));
        assertEquals("SELECT new_expr FROM events WHERE n > ? AND id = ?", result.rawSql());
        assertEquals(raw.parameters(), result.parameters());
        assertSame(result, named.adapt(result));
    }

    @Test
    void structuredSubQueryProjectionRetainsItsBindings() {
        final SubQuery query = new SubQuery("t", "old_column", Filters.eq("id", 3L));
        final SubQuery next = assertInstanceOf(SubQuery.class, ADAPTER.adapt(query));
        assertEquals(List.of("new_column"), next.selectPropNames());
        assertSame(query.condition(), next.condition());
        assertEquals(List.of(3L), next.parameters());
        assertSame(next, ADAPTER.adapt(next));
    }

    @ParameterizedTest
    @EnumSource(value = Operator.class, names = { "ALL", "ANY", "SOME" })
    void quantifiedComparisonsRewriteOnlyTheNestedProjection(final Operator operator) {
        final SubQuery original = new SubQuery("events", "old_column", Filters.eq("id", 3L));
        final Condition quantifier = switch (operator) {
            case ALL -> Filters.all(original);
            case ANY -> Filters.any(original);
            case SOME -> Filters.some(original);
            default -> throw new AssertionError(operator);
        };
        final Binary comparison = Filters.gt("score", quantifier);
        final Binary adapted = assertInstanceOf(Binary.class, ADAPTER.adapt(comparison));
        final Condition operand = assertInstanceOf(Condition.class, adapted.propValue());

        assertEquals(quantifier.getClass(), operand.getClass());
        assertEquals(operator, operand.operator());
        assertEquals(quantifier.toString().replace("old_column", "new_column"), operand.toString());
        assertEquals(List.of(3L), adapted.parameters());
        assertSame(adapted, ADAPTER.adapt(adapted));
        assertSame(quantifier, comparison.propValue());
    }

    @ParameterizedTest
    @MethodSource("operators")
    void changedExpressionsKeepTheOperatorAndParameterOrder(final Condition condition) {
        final String original = condition.toString();
        final Condition result = ADAPTER.adapt(condition);
        assertNotSame(condition, result);
        assertEquals(condition.operator(), result.operator());
        assertEquals(condition.parameters(), result.parameters());
        assertEquals(original.replace("old_expr", "new_expr").replace("old_column", "new_column"), result.toString());
        assertEquals(original, condition.toString());
        assertSame(result, ADAPTER.adapt(result));
    }

    static List<Condition> operators() {
        final var predicate = Filters.and(Filters.gt("id", 2L), Filters.expr("n < old_expr"), Filters.lt("score", 4));
        final var query = new SubQuery("events", "id", predicate);
        final var on = Filters.on(predicate);
        final var pair = new SubQuery("events", List.of("x", "y"), predicate);
        return List.of(Filters.join("events", on), Filters.leftJoin("events", on), Filters.innerJoin("events", on), Filters.rightJoin("events", on),
                Filters.fullJoin("events", on), Filters.union(query), Filters.unionAll(query), Filters.intersect(query), Filters.except(query),
                Filters.minus(query), Filters.in("old_column", query), Filters.notIn("old_column", query), Filters.between("old_column", 2, 4),
                Filters.notBetween("age", 2, Filters.expr("old_expr")), Filters.binary("age", Operator.NOT_IN, List.of(1, Filters.expr("old_expr"), 5)),
                Filters.in("old_column", List.of(1, 3)), Filters.notIn("old_column", List.of(1, 3)), Filters.not(predicate), Filters.exists(query),
                Filters.notExists(query), Filters.eq("id", Filters.any(query)), Filters.gt("id", Filters.all(query)), Filters.ne("id", Filters.some(query)),
                // Unchanged tuple columns still need the rewritten subquery, and changed columns keep their order.
                Filters.in(List.of("a", "b"), pair), Filters.notIn(List.of("a", "old_column"), pair),
                Filters.in("id", new SubQuery(Account.class, List.of("old_column"), Filters.eq("id", 3L))),
                Filters.exists(new SubQuery(Account.class, List.of("id"), predicate)));
    }

    public static class Account {
        private long id;

        public long getId() {
            return id;
        }

        public void setId(final long id) {
            this.id = id;
        }
    }

    @Test
    void structuredSubQueryFromAnEntityClassKeepsTheClass() {
        final SubQuery query = new SubQuery(Account.class, List.of("old_column"), Filters.expr("old_expr > 1"));
        final SubQuery next = assertInstanceOf(SubQuery.class, ADAPTER.adapt(query));
        assertSame(Account.class, next.entityClass());
        assertEquals(List.of("new_column"), next.selectPropNames());
        assertEquals(Filters.where(Filters.expr("new_expr > 1")), next.condition());
    }

    // An application operand whose accessor yields the next ID on each call. The bound value shows which read was rendered.
    private static Condition countingOperand(final AtomicInteger reads, final boolean negation) {
        final Condition initial = Filters.eq("id", 0L);
        return negation ? new Not(initial) {
            @Override
            public Condition condition() {
                return Filters.eq("id", (long) reads.incrementAndGet());
            }
        } : new Cell(Operator.NOT, initial) {
            @Override
            public Condition condition() {
                return Filters.eq("id", (long) reads.incrementAndGet());
            }
        };
    }

    static List<Function<Condition, Condition>> rebuiltParents() {
        final Condition literal = Filters.expr("old_expr = 1");
        final Condition other = Filters.eq("score", 4);
        return List.of(operand -> Filters.and(operand, literal), // a flat pair
                operand -> Filters.or(operand, other, literal), // a wider junction
                operand -> Filters.and(Filters.or(operand, other), literal), // an unchanged group under a rebuilt parent
                // XOR repeats the operand directly and inside an unchanged NOT.
                operand -> Filters.or(Filters.and(operand, Filters.not(literal)), Filters.and(Filters.not(operand), literal)),
                operand -> Filters.not(Filters.and(Filters.not(operand), literal)), operand -> Criteria.builder().where(Filters.and(operand, literal)).build(),
                // Only HAVING changes, so the Criteria is rebuilt around the original WHERE.
                operand -> Criteria.builder().where(Filters.and(operand, other)).groupBy("score").having(literal).build(),
                operand -> Criteria.builder().where(operand).having(Filters.and(Filters.expr("COUNT(*) > 1"), literal)).build(),
                // Only WHERE changes, so the Criteria is rebuilt around the original HAVING.
                operand -> Criteria.builder().where(literal).groupBy("score").having(Filters.or(operand, other)).build(),
                operand -> Criteria.builder().where(literal).groupBy(Filters.and(operand, other)).build(),
                operand -> Criteria.builder().where(literal).orderBy(Filters.and(operand, other)).build(), operand -> new Where(Filters.and(operand, other)) {
                }, operand -> Criteria.builder().join("old_column", Filters.on(Filters.and(operand, Filters.expr("t.id = 7")))).build(),
                operand -> Criteria.builder().join("old_column", Filters.and(operand, Filters.expr("t.id = 7"))).build());
    }

    @ParameterizedTest
    @MethodSource("rebuiltParents")
    void rebuiltParentsReadAnApplicationOperandOnlyOnce(final Function<Condition, Condition> parent) {
        for (final boolean negation : new boolean[] { true, false }) {
            final AtomicInteger reads = new AtomicInteger();
            final Condition original = parent.apply(countingOperand(reads, negation));
            reads.set(0); // Constructing the parents checks the operand.
            final Condition adapted = ADAPTER.adapt(original);
            assertNotSame(original, adapted);
            final var sp = Dsl.PSC.select("id").from("t").append(adapted).build();
            assertEquals(1, reads.get(), sp.query());
            assertTrue(sp.parameters().contains(1L), sp.parameters().toString());
            assertFalse(sp.parameters().contains(2L), sp.parameters().toString());
            assertFalse(sp.query().contains("old_"), sp.query());
        }
    }

    static List<Function<AtomicInteger, Condition>> rebuiltClausesAndValues() {
        final Condition literal = Filters.expr("old_expr = 1");
        final SubQuery query = new SubQuery("events", "id", Filters.eq("id", 5L));
        return List.of(reads -> Criteria.builder().where(literal).groupBy("score").add(new Having(Filters.eq("score", 0L)) {
            @Override
            public Condition condition() {
                return Filters.eq("score", (long) reads.incrementAndGet());
            }
        }).build(), reads -> Criteria.builder().where(literal).add(new GroupBy(Filters.expr("score")) {
            @Override
            public Condition condition() {
                reads.incrementAndGet();
                return Filters.expr("score");
            }
        }).build(), reads -> Criteria.builder().where(literal).add(new OrderBy(Filters.expr("score DESC")) {
            @Override
            public Condition condition() {
                reads.incrementAndGet();
                return Filters.expr("score DESC");
            }
        }).build(), reads -> Criteria.builder().join("old_column", new On(Filters.eq("t.id", 0L)) {
            @Override
            public Condition condition() {
                return Filters.eq("t.id", (long) reads.incrementAndGet());
            }
        }).build(), reads -> Filters.eq("old_column", new Any(query) {
            @Override
            public Condition condition() {
                reads.incrementAndGet();
                return query;
            }
        }), reads -> Filters.gt("old_column", new All(query) {
            @Override
            public Condition condition() {
                reads.incrementAndGet();
                return query;
            }
        }), reads -> Filters.ne("old_column", new Some(query) {
            @Override
            public Condition condition() {
                reads.incrementAndGet();
                return query;
            }
        }));
    }

    @ParameterizedTest
    @MethodSource("rebuiltClausesAndValues")
    void rebuiltParentsReadAnApplicationClauseOrValueOnlyOnce(final Function<AtomicInteger, Condition> factory) {
        final AtomicInteger reads = new AtomicInteger();
        final Condition original = factory.apply(reads);
        reads.set(0); // Constructing the parents checks the application object.
        final Condition adapted = ADAPTER.adapt(original);
        assertNotSame(original, adapted);
        final var sp = Dsl.PSC.select("id").from("t").append(adapted).build();
        assertEquals(1, reads.get(), sp.query());
        assertFalse(sp.parameters().contains(2L), sp.parameters().toString());
        assertFalse(sp.query().contains("old_"), sp.query());
    }

    @Test
    void anUnchangedParentLeavesItsApplicationOperandToTheBuilder() {
        final AtomicInteger reads = new AtomicInteger();
        final Condition operand = countingOperand(reads, true);
        final Condition original = Filters.and(Filters.or(operand, Filters.eq("score", 4)), Filters.expr("id > 0"));
        final Criteria criteria = Criteria.builder().where(original).having(Filters.expr("COUNT(*) > 1")).build();
        reads.set(0);
        assertSame(original, ADAPTER.adapt(original));
        assertSame(criteria, ADAPTER.adapt(criteria));
        assertEquals(0, reads.get());
        assertEquals(List.of(1L, 4), Dsl.PSC.select("id").from("t").append(original).build().parameters());
        assertEquals(1, reads.get());
    }

    @Test
    void anUnchangedCustomJunctionIsCapturedWithoutRereadingItsOperands() {
        final AtomicInteger reads = new AtomicInteger();
        final AtomicInteger lists = new AtomicInteger();
        final Condition operand = countingOperand(reads, true);
        final Junction group = new Junction(Operator.AND) {
            @Override
            public ImmutableList<Condition> conditions() {
                lists.incrementAndGet();
                return ImmutableList.of(operand, Filters.eq("score", 4));
            }
        };
        final Junction adapted = assertInstanceOf(Junction.class, ADAPTER.adapt(group));
        assertEquals(Junction.class, adapted.getClass());
        assertEquals(List.of(1L, 4), Dsl.PSC.select("id").from("t").append(adapted).build().parameters());
        assertEquals(1, reads.get());
        assertEquals(1, lists.get());
        assertSame(adapted, ADAPTER.adapt(adapted));
        assertEquals(1, reads.get());
    }

    @Test
    void joinSourcesAndStructuredSubqueryTablesUseTheColumnRules() {
        final var predicate = Filters.on(Filters.eq("t.id", 3L));
        final List<Condition> clauses = List.of(Filters.join(List.of("old_column", "t"), predicate), Filters.crossJoin("old_column"),
                Filters.naturalJoin("old_column"), Filters.leftJoin("old_column", Filters.using("id", "old_column")),
                new SubQuery("old_column", "id", Filters.eq("id", 1)));
        for (final Condition clause : clauses) {
            final Condition changed = ADAPTER.adapt(clause);
            assertEquals(clause.toString().replace("old_column", "new_column"), changed.toString());
            assertEquals(clause.parameters(), changed.parameters());
            assertSame(changed, ADAPTER.adapt(changed));
        }
    }

    @Test
    void joinsWithoutAnExpressionKeepTheirOriginalClause() {
        final var cross = Filters.crossJoin("t");
        final var using = Filters.join("t", Filters.using("id"));
        final var join = Filters.leftJoin("t", Filters.on("t.id", "u.id"));
        assertSame(cross, ADAPTER.adapt(cross));
        assertSame(using, ADAPTER.adapt(using));
        assertSame(join, ADAPTER.adapt(join));
    }

    @Test
    void changedJoinSourceDoesNotHideAnInvalidApplicationOnClause() {
        final AtomicBoolean built = new AtomicBoolean();
        final On custom = new On(Filters.eq("t.id", 1L)) {
            @Override
            public Condition condition() {
                return built.get() ? null : super.condition();
            }
        };
        final Criteria criteria = Criteria.builder().join("old_column", custom).build();
        built.set(true);

        assertThrows(IllegalArgumentException.class, () -> ADAPTER.adapt(criteria));
    }

    @Test
    void customHavingReturningNullAfterConstructionThrowsIllegalArgumentException() {
        // Criteria builders can validate the operand more than once. Invalidate it only after build().
        final AtomicBoolean built = new AtomicBoolean();
        final Having customHaving = new Having(Filters.eq("score", 1)) {
            @Override
            public Condition condition() {
                return built.get() ? null : super.condition();
            }
        };
        final Criteria criteria = Criteria.builder().where(Filters.expr("old_expr = 1")).groupBy("score").add(customHaving).build();
        built.set(true);

        assertThrows(IllegalArgumentException.class, () -> ADAPTER.adapt(criteria));
    }

    @Test
    void membershipBinaryWithNonListValueAdaptsOperandAndInvalidStructuralChildrenAreRejected() {
        // Binary with IN operator whose value is not a List falls back to operand(value).
        final Binary inExpr = Filters.binary("id", Operator.IN, Filters.expr("old_expr"));
        final Binary adapted = assertInstanceOf(Binary.class, ADAPTER.adapt(inExpr));
        assertEquals(Filters.expr("new_expr"), adapted.propValue());

        // Criteria, Join, and SubQuery are rejected as predicates inside a custom Junction or Where.
        final List<Condition> invalidChildren = List.of(Criteria.builder().build(), Filters.join("t", Filters.on("t.id", "u.id")),
                new SubQuery("events", "id", Filters.eq("id", 1L)));
        for (final Condition invalid : invalidChildren) {
            final Junction group = new Junction(Operator.OR) {
                @Override
                public ImmutableList<Condition> conditions() {
                    return ImmutableList.of(invalid);
                }
            };
            final Where where = new Where(Filters.eq("id", 1L)) {
                @Override
                public Condition condition() {
                    return invalid;
                }
            };
            assertThrows(IllegalArgumentException.class, () -> ADAPTER.adapt(group), invalid.getClass().getSimpleName());
            assertThrows(IllegalArgumentException.class, () -> ADAPTER.adapt(where), invalid.getClass().getSimpleName());
        }
    }

    @Test
    void unchangedBuiltInSubgroupsJoinsUsingAndSortClausesAreReusedAcrossRebuilds() {
        // Unchanged built-in OR inside rebuilt AND hits SnapshotFrame.finish() with changed == null;
        // a built-in OR with two custom operands hits SnapshotFrame.advance() with changed != null on the second operand.
        final Condition unchangedOr = Filters.or(Filters.eq("id", 1L), Filters.eq("score", 2));
        final Junction rebuilt = assertInstanceOf(Junction.class, ADAPTER.adapt(Filters.and(unchangedOr, Filters.expr("old_expr"))));
        assertSame(unchangedOr, rebuilt.conditions().get(0));
        assertEquals(Filters.expr("new_expr"), rebuilt.conditions().get(1));

        final AtomicInteger firstReads = new AtomicInteger();
        final AtomicInteger secondReads = new AtomicInteger();
        final Condition twoCustomOr = Filters.or(countingOperand(firstReads, true), countingOperand(secondReads, true));
        final Condition parentWithTwoCustom = Filters.and(twoCustomOr, Filters.expr("old_expr"));
        firstReads.set(0);
        secondReads.set(0);
        final Condition rebuiltTwoCustom = ADAPTER.adapt(parentWithTwoCustom);
        assertEquals(1, firstReads.get());
        assertEquals(1, secondReads.get());
        assertTrue(rebuiltTwoCustom.toString().contains("new_expr"));

        // Unchanged Join (not a Clause) and unchanged built-in GroupBy/OrderBy with non-SqlExpression operands inside a rebuilt Criteria.
        final var join = Filters.join("t", Filters.on("t.id", "u.id"));
        final var groupBy = Filters.groupBy(Filters.eq("id", 1L));
        final var orderBy = Filters.orderBy(Filters.eq("score", 2));
        final Criteria criteria = Criteria.builder().add(join).where(Filters.expr("old_expr = 1")).add(groupBy).add(orderBy).build();
        final Criteria adaptedCriteria = assertInstanceOf(Criteria.class, ADAPTER.adapt(criteria));
        assertSame(join, adaptedCriteria.joins().get(0));
        assertSame(groupBy, adaptedCriteria.groupBy());
        assertSame(orderBy, adaptedCriteria.orderBy());
        assertTrue(adaptedCriteria.where().toString().contains("new_expr = 1"));

        // Join whose table changes while its Using clause is unchanged keeps the Using instance directly.
        final var using = Filters.using("id");
        final var leftJoin = Filters.leftJoin("old_column", using);
        final var adaptedJoin = ADAPTER.adapt(leftJoin);
        assertEquals(leftJoin.toString().replace("old_column", "new_column"), adaptedJoin.toString());
    }

    @Test
    void customOnWithMismatchedOperatorIsLeftForJoinValidation() {
        final AtomicBoolean built = new AtomicBoolean();
        final On customOn = new On(Filters.eq("t.id", 1L)) {
            @Override
            public Operator operator() {
                return built.get() ? Operator.WHERE : Operator.ON;
            }
        };
        final var join = Filters.join("old_column", customOn);
        built.set(true);
        assertThrows(IllegalArgumentException.class, () -> ADAPTER.adapt(join));
    }

    @Test
    void capturedQuantifierHandlesBuiltInAndMismatchedCustomValues() {
        final SubQuery unchangedQuery = new SubQuery("events", "id", Filters.eq("id", 5L));

        // Built-in quantifier on a renamed column returns the built-in value directly.
        final All builtInAll = Filters.all(unchangedQuery);
        final Binary adaptedBuiltIn = assertInstanceOf(Binary.class, ADAPTER.adapt(Filters.eq("old_column", builtInAll)));
        assertSame(builtInAll, adaptedBuiltIn.propValue());
        assertEquals("new_column", adaptedBuiltIn.propName());

        // Custom non-quantifier Condition (custom SubQuery) as Binary value falls through to return value.
        final SubQuery customSubQuery = new SubQuery("events", "id", Filters.eq("id", 5L)) {
        };
        final Binary adaptedSubQuery = assertInstanceOf(Binary.class, ADAPTER.adapt(Filters.eq("old_column", customSubQuery)));
        assertSame(customSubQuery, adaptedSubQuery.propValue());

        // Custom All, Any, Some with mismatched operator or non-SubQuery condition fall through to return value for constructor validation.
        final AtomicBoolean mutate = new AtomicBoolean();
        final List<Condition> mismatchedQuantifiers = List.of(new All(unchangedQuery) {
            @Override
            public Operator operator() {
                return mutate.get() ? Operator.ANY : Operator.ALL;
            }
        }, new All(unchangedQuery) {
            @Override
            public Condition condition() {
                return mutate.get() ? Filters.eq("id", 1L) : unchangedQuery;
            }
        }, new Any(unchangedQuery) {
            @Override
            public Operator operator() {
                return mutate.get() ? Operator.ALL : Operator.ANY;
            }
        }, new Any(unchangedQuery) {
            @Override
            public Condition condition() {
                return mutate.get() ? Filters.eq("id", 1L) : unchangedQuery;
            }
        }, new Some(unchangedQuery) {
            @Override
            public Operator operator() {
                return mutate.get() ? Operator.ALL : Operator.SOME;
            }
        }, new Some(unchangedQuery) {
            @Override
            public Condition condition() {
                return mutate.get() ? Filters.eq("id", 1L) : unchangedQuery;
            }
        });
        for (final Condition quantifier : mismatchedQuantifiers) {
            mutate.set(false);
            final Binary binary = Filters.eq("old_column", quantifier);
            mutate.set(true);
            assertThrows(IllegalArgumentException.class, () -> ADAPTER.adapt(binary));
        }
    }

    @Test
    void capturedClauseLeavesCustomClausesWithMismatchedOperatorsForCriteriaValidation() {
        final Condition changedWhere = Filters.expr("old_expr = 1");
        final AtomicBoolean mutate = new AtomicBoolean();

        final List<Criteria> mismatched = List.of(Criteria.builder().where(changedWhere).add(new OrderBy(Filters.expr("id")) {
            @Override
            public Operator operator() {
                return mutate.get() ? Operator.HAVING : Operator.ORDER_BY;
            }
        }).build(), Criteria.builder().where(changedWhere).add(new OrderBy(Filters.expr("id")) {
            @Override
            public Operator operator() {
                return mutate.get() ? Operator.GROUP_BY : Operator.ORDER_BY;
            }
        }).build(), Criteria.builder().where(changedWhere).groupBy("score").add(new Having(Filters.eq("score", 1)) {
            @Override
            public Operator operator() {
                return mutate.get() ? Operator.ORDER_BY : Operator.HAVING;
            }
        }).build(), Criteria.builder().where(changedWhere).groupBy("score").add(new Having(Filters.eq("score", 1)) {
            @Override
            public Operator operator() {
                return mutate.get() ? Operator.LIMIT : Operator.HAVING;
            }
        }).build());

        mutate.set(true);
        for (final Criteria criteria : mismatched) {
            assertThrows(IllegalArgumentException.class, () -> ADAPTER.adapt(criteria));
        }
    }
}
