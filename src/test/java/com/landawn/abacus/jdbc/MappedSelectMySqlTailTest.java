package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.List;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;
import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.query.AbstractQueryBuilder.SP;
import com.landawn.abacus.query.Dsl;
import com.landawn.abacus.query.SqlDialect;
import com.landawn.abacus.util.ImmutableList;

class MappedSelectMySqlTailTest extends TestBase {
    public record Item(long ownerCode) {
    }

    @ParameterizedTest
    @ValueSource(strings = { ")", "(" })
    void unbalancedDecoyInALiteralDoesNotCaptureTheOuterProjection(final String unmatched) {
        final Dsl dsl = Dsl.forDialect(Dsl.PSC.sqlDialect().toBuilder().productInfo(SqlDialect.ProductInfo.of("MySQL", "8")).build());
        final var bean = ParserUtil.getBeanInfo(Item.class);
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
}
