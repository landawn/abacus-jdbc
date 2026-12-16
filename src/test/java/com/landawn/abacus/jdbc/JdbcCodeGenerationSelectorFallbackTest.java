package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.when;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple2;

/**
 * The field/column selectors of entity code generation ({@code idFields}, {@code readOnlyFields},
 * {@code nonUpdatableFields}, {@code fieldTypeAnnotationArguments}) follow the rule pinned for {@code excludedFields}: a
 * name selects the generated field or the column it names exactly; otherwise it falls back to a case-insensitive match
 * against the column name, but not when it exactly names a column of the result or a generated field (such a name selects
 * only that one).
 *
 * <p>The columns: {@code id} (field {@code id}), {@code full_name} (field {@code fullName}), {@code FULLNAME} (field
 * {@code fullname}) and {@code Other} (field {@code other}). The selector {@code fullName} equals the column
 * {@code FULLNAME} ignoring case, but names the field of {@code full_name} exactly.</p>
 */
class JdbcCodeGenerationSelectorFallbackTest extends JdbcCodeGenerationUtilTestSupport {

    private static final Map<String, String> FIELD_NAMES = Map.of("id", "id", "full_name", "fullName", "FULLNAME", "fullname", "Other", "other");

    private static final Pattern FIELD_PATTERN = Pattern.compile("((?:    @\\S.*\\n)+)    private \\S+ (\\w+);");

    @BeforeEach
    void setUpColumns() throws SQLException {
        when(resultSetMetaData.getColumnCount()).thenReturn(4);
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("full_name");
        when(resultSetMetaData.getColumnLabel(3)).thenReturn("FULLNAME");
        when(resultSetMetaData.getColumnLabel(4)).thenReturn("Other");

        for (int i = 1; i <= 4; i++) {
            when(resultSetMetaData.getColumnClassName(i)).thenReturn("java.lang.String");
        }
    }

    private static EntityCodeConfig.EntityCodeConfigBuilder config() {
        return EntityCodeConfig.builder().className("People").fieldNameConverter((table, column) -> FIELD_NAMES.get(column));
    }

    private String generate(final EntityCodeConfig config) {
        return JdbcCodeGenerationUtil.generateEntityClass("people", resultSet, config);
    }

    /** Returns the names of the generated fields that carry an annotation line starting with the given text, in order. */
    private static List<String> fieldsAnnotatedWith(final String code, final String annotationStart) {
        final List<String> result = new ArrayList<>();
        final Matcher matcher = FIELD_PATTERN.matcher(code);

        while (matcher.find()) {
            if (("\n" + matcher.group(1)).contains("\n    " + annotationStart)) {
                result.add(matcher.group(2));
            }
        }

        return result;
    }

    @Test
    void exactExclusionDoesNotUseTheCallersCaseInsensitiveComparator() {
        final Set<String> excluded = new TreeSet<>(String.CASE_INSENSITIVE_ORDER);
        excluded.add("fullName");
        final String code = generate(config().excludedFields(excluded).build());
        assertEquals(List.of("id", "fullname", "other"), fieldsAnnotatedWith(code, "@Column("));
        assertEquals(Set.of("fullName"), excluded);
    }

    @Test
    void aConverterCannotChangeTheValidatedSelectionOrClassBodyMidGeneration() {
        final List<String> excluded = new ArrayList<>(List.of("Other"));
        final List<Tuple2<String, String>> typeArguments = new ArrayList<>(List.of(argument("FullName", "Original")));
        final EntityCodeConfig config = config().excludedFields(excluded)
                .fieldTypeAnnotationArguments(typeArguments)
                .additionalClassBodySource("private long extra;")
                .generateCopyMethod(true)
                .build();
        config.setFieldNameConverter((table, column) -> {
            excluded.clear();
            typeArguments.clear();
            config.setAdditionalClassBodySource("private long replacement;");
            return FIELD_NAMES.get(column);
        });

        final String first = generate(config);
        assertEquals(List.of("id", "fullName", "fullname"), fieldsAnnotatedWith(first, "@Column("));
        assertEquals(List.of("fullname"), fieldsAnnotatedWith(first, "@Type(name = \"Original\")"));
        assertTrue(first.contains("private long extra;") && first.contains("copy.extra = this.extra;"), first);

        final String next = generate(config);
        assertEquals(List.of("id", "fullName", "fullname", "other"), fieldsAnnotatedWith(next, "@Column("));
        assertTrue(next.contains("private long replacement;") && next.contains("copy.replacement = this.replacement;"), next);
    }

    // ---- idFields ----

    private List<String> idFieldsOf(final Collection<String> idFields) {
        return fieldsAnnotatedWith(generate(config().idFields(idFields).build()), "@Id\n");
    }

    @Test
    void anIdSelectorExactlyNamingAFieldOrColumnSelectsOnlyThatOne() {
        // "fullName" is the field of full_name; it must not also select column FULLNAME case-insensitively.
        assertEquals(List.of("fullName"), idFieldsOf(List.of("fullName")));
        assertEquals(List.of("fullname"), idFieldsOf(List.of("fullname")));
        assertEquals(List.of("fullname"), idFieldsOf(List.of("FULLNAME")));
        assertEquals(List.of("fullName"), idFieldsOf(List.of("full_name")));
        assertEquals(List.of("fullName", "fullname"), idFieldsOf(Set.of("fullName", "FULLNAME")));
    }

    @Test
    void anIdSelectorNamingNothingExactlyFallsBackToTheColumnNameIgnoringCase() {
        assertEquals(List.of("fullname"), idFieldsOf(List.of("FullName")));
        assertEquals(List.of("fullName"), idFieldsOf(List.of("FULL_NAME")));
        assertEquals(List.of("other"), idFieldsOf(List.of("OTHER")));
        assertEquals(List.of("id", "other"), idFieldsOf(List.of("ID", "oTHER")));
        // Field names are matched only exactly: "FULLNAME_" or "Fullname2" name nothing.
        assertEquals(List.of(), idFieldsOf(List.of("full-name", "Fullname2")));
    }

    // An explicit match skips primary-key discovery. A selector that exactly names a column
    // selects only that column, so when that column is excluded it selects nothing (it must not fall back to another column
    // spelled like it), and the primary keys are auto-detected.
    @Test
    void anIdSelectorExactlyNamingAnExcludedColumnSelectsNothingSoPrimaryKeysAreDetected() throws SQLException {
        final Statement stmt = Mockito.mock(Statement.class);
        final ResultSet pkRs = Mockito.mock(ResultSet.class);
        when(resultSet.getStatement()).thenReturn(stmt);
        when(stmt.getConnection()).thenReturn(connection);
        when(databaseMetaData.getPrimaryKeys(null, null, "people")).thenReturn(pkRs);
        when(pkRs.next()).thenReturn(true, false, true, false);
        when(pkRs.getString("COLUMN_NAME")).thenReturn("id");
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("name");
        when(resultSetMetaData.getColumnLabel(3)).thenReturn("NAME");
        final Map<String, String> fieldNames = Map.of("id", "id", "name", "lowerName", "NAME", "upperName", "Other", "other");
        final EntityCodeConfig.EntityCodeConfigBuilder config = EntityCodeConfig.builder()
                .className("People")
                .fieldNameConverter((table, column) -> fieldNames.get(column));

        // "NAME" names the excluded column exactly: no generated field is selected, so the primary key is detected.
        String code = generate(config.excludedFields(List.of("NAME")).idFields(List.of("NAME")).build());
        assertTrue(code.contains(" lowerName;") && !code.contains(" upperName;"), code);
        assertEquals(List.of("id"), fieldsAnnotatedWith(code, "@Id\n"));

        // "Name" names nothing exactly and falls back to the remaining column name: configured, so nothing is detected.
        code = generate(config.excludedFields(List.of("NAME")).idFields(List.of("Name")).build());
        assertEquals(List.of("lowerName"), fieldsAnnotatedWith(code, "@Id\n"));

        // A selector naming nothing at all selects nothing either: the primary key is detected.
        code = generate(config.excludedFields(List.of("NAME")).idFields(List.of("nothing")).build());
        assertEquals(List.of("id"), fieldsAnnotatedWith(code, "@Id\n"));
    }

    // ---- readOnlyFields and nonUpdatableFields ----

    @Test
    void aReadOnlyOrNonUpdatableSelectorExactlyNamingAFieldOrColumnSelectsOnlyThatOne() {
        String code = generate(config().readOnlyFields(List.of("fullName")).nonUpdatableFields(List.of("fullname")).build());
        assertEquals(List.of("fullName"), fieldsAnnotatedWith(code, "@ReadOnly\n"));
        assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@NonUpdatable\n"));

        code = generate(config().readOnlyFields(List.of("FULLNAME")).nonUpdatableFields(List.of("full_name")).build());
        assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@ReadOnly\n"));
        assertEquals(List.of("fullName"), fieldsAnnotatedWith(code, "@NonUpdatable\n"));
    }

    @Test
    void aReadOnlyOrNonUpdatableSelectorNamingNothingExactlyFallsBackToTheColumnNameIgnoringCase() {
        String code = generate(config().readOnlyFields(List.of("FullName", "OTHER")).nonUpdatableFields(List.of("Full_Name")).build());
        assertEquals(List.of("fullname", "other"), fieldsAnnotatedWith(code, "@ReadOnly\n"));
        assertEquals(List.of("fullName"), fieldsAnnotatedWith(code, "@NonUpdatable\n"));

        code = generate(config().readOnlyFields(List.of("Full_Name")).nonUpdatableFields(List.of("FullName", "Id")).build());
        assertEquals(List.of("fullName"), fieldsAnnotatedWith(code, "@ReadOnly\n"));
        assertEquals(List.of("id", "fullname"), fieldsAnnotatedWith(code, "@NonUpdatable\n"));

        // Both spellings of one column are honored, so a conflict through the fallback is still rejected...
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> generate(config().readOnlyFields(List.of("fullname")).nonUpdatableFields(List.of("FullName")).build()));
        assertTrue(failure.getMessage().contains("Field 'fullname' (column 'FULLNAME') can't be read-only and non-updatable at the same time"),
                failure.getMessage());

        // ... while "fullName" (the field of full_name) and "FULLNAME" (the column) select different fields.
        code = generate(config().readOnlyFields(List.of("fullName")).nonUpdatableFields(List.of("FULLNAME")).build());
        assertEquals(List.of("fullName"), fieldsAnnotatedWith(code, "@ReadOnly\n"));
        assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@NonUpdatable\n"));
    }

    // ---- several columns matched by one selector ----

    // BUG FIX: the case-insensitive fallback of idFields, readOnlyFields and nonUpdatableFields was used up by the first
    // column it matched, so of two columns whose names differ only in case ("Name" and "NAME") only the first was selected,
    // while excludedFields and fieldTypeAnnotationArguments apply such a selector to every column it matches.
    @Test
    void aFallbackSelectorSelectsEveryColumnItMatches() throws SQLException {
        when(resultSetMetaData.getColumnLabel(2)).thenReturn("Name");
        when(resultSetMetaData.getColumnLabel(3)).thenReturn("NAME");
        final Map<String, String> fieldNames = Map.of("id", "id", "Name", "name1", "NAME", "name2", "Other", "other");
        final EntityCodeConfig.EntityCodeConfigBuilder config = EntityCodeConfig.builder()
                .className("People")
                .fieldNameConverter((table, column) -> fieldNames.get(column));

        String code = generate(config.idFields(List.of("name")).build());
        assertEquals(List.of("name1", "name2"), fieldsAnnotatedWith(code, "@Id\n"));

        code = generate(config.idFields(null).readOnlyFields(List.of("name")).build());
        assertEquals(List.of("name1", "name2"), fieldsAnnotatedWith(code, "@ReadOnly\n"));

        code = generate(config.readOnlyFields(null).nonUpdatableFields(List.of("name")).build());
        assertEquals(List.of("name1", "name2"), fieldsAnnotatedWith(code, "@NonUpdatable\n"));

        code = generate(config.nonUpdatableFields(null).fieldTypeAnnotationArguments(List.of(argument("name", "A"))).build());
        assertEquals(List.of("name1", "name2"), fieldsAnnotatedWith(code, "@Type(name = \"A\")\n"));

        code = generate(config.fieldTypeAnnotationArguments(null).excludedFields(List.of("name")).build());
        assertTrue(!code.contains(" name1;") && !code.contains(" name2;") && code.contains(" other;"), code);

        // So a conflict through the fallback is rejected for both columns' field.
        final IllegalArgumentException failure = assertThrows(IllegalArgumentException.class,
                () -> generate(config.excludedFields(null).readOnlyFields(List.of("name")).nonUpdatableFields(List.of("NAME")).build()));
        assertTrue(failure.getMessage().contains("Field 'name2' (column 'NAME') can't be read-only and non-updatable at the same time"), failure.getMessage());
    }

    // An exact selector selects the column whose field or column name it equals; a column selected by its field name
    // leaves a selector equal to its column name to another column whose field has that name (field fullName of column
    // full_name, and field full_name of column Other), as before the case-insensitive fallback was added. Removing both
    // names took it away from the second column.
    @Test
    void anExactSelectorOfOneColumnsFieldNameAndAnotherColumnsColumnName() {
        final Map<String, String> fieldNames = Map.of("id", "id", "full_name", "fullName", "FULLNAME", "fullname", "Other", "full_name");
        final EntityCodeConfig.EntityCodeConfigBuilder config = EntityCodeConfig.builder()
                .className("People")
                .fieldNameConverter((table, column) -> fieldNames.get(column));
        final List<String> selectors = List.of("fullName", "full_name");

        assertEquals(List.of("fullName", "full_name"), fieldsAnnotatedWith(generate(config.idFields(selectors).build()), "@Id\n"));
        assertEquals(List.of("fullName", "full_name"), fieldsAnnotatedWith(generate(config.idFields(null).readOnlyFields(selectors).build()), "@ReadOnly\n"));
        assertEquals(List.of("fullName", "full_name"),
                fieldsAnnotatedWith(generate(config.readOnlyFields(null).nonUpdatableFields(selectors).build()), "@NonUpdatable\n"));

        // One name that is the column name of the first column and the field name of the third selects the first only.
        assertEquals(List.of("fullName"), fieldsAnnotatedWith(generate(config.nonUpdatableFields(null).idFields(List.of("full_name")).build()), "@Id\n"));
        assertEquals(List.of("fullName"), fieldsAnnotatedWith(generate(config.idFields(null).readOnlyFields(List.of("full_name")).build()), "@ReadOnly\n"));
    }

    // ---- fieldTypeAnnotationArguments ----

    @SafeVarargs
    private String generateWithTypeArguments(final Tuple2<String, String>... arguments) {
        return generate(config().fieldTypeAnnotationArguments(List.of(arguments)).build());
    }

    private static Tuple2<String, String> argument(final String name, final String typeName) {
        return Tuple.of(name, "name = \"" + typeName + "\"");
    }

    @Test
    void aTypeArgumentSelectorExactlyNamingAFieldOrColumnSelectsOnlyThatOne() {
        String code = generateWithTypeArguments(argument("fullName", "A"));
        assertEquals(List.of("fullName"), fieldsAnnotatedWith(code, "@Type(name = \"A\")\n"));
        assertEquals(List.of("fullName"), fieldsAnnotatedWith(code, "@Type("));

        code = generateWithTypeArguments(argument("FULLNAME", "A"), argument("full_name", "B"));
        assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@Type(name = \"A\")\n"));
        assertEquals(List.of("fullName"), fieldsAnnotatedWith(code, "@Type(name = \"B\")\n"));
    }

    @Test
    void aTypeArgumentSelectorNamingNothingExactlyFallsBackToTheColumnNameIgnoringCase() {
        String code = generateWithTypeArguments(argument("FullName", "A"), argument("OTHER", "B"));
        assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@Type(name = \"A\")\n"));
        assertEquals(List.of("other"), fieldsAnnotatedWith(code, "@Type(name = \"B\")\n"));
        assertEquals(List.of("fullname", "other"), fieldsAnnotatedWith(code, "@Type("));

        // Of two fallback tuples of one column, the last one wins.
        code = generateWithTypeArguments(argument("FullName", "A"), argument("fULLNAME", "B"));
        assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@Type(name = \"B\")\n"));
        assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@Type("));

        code = generateWithTypeArguments(argument("fULLNAME", "B"), argument("FullName", "A"));
        assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@Type(name = \"A\")\n"));
        assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@Type("));
    }

    @Test
    void anExactTypeArgumentTupleBeatsTheFallbackTuples() {
        // The tuple naming the field exactly wins, wherever it stands; then the one naming the column exactly.
        String code = generateWithTypeArguments(argument("FullName", "A"), argument("fullname", "C"), argument("fULLNAME", "B"));
        assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@Type(name = \"C\")\n"));
        assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@Type("));

        code = generateWithTypeArguments(argument("FULLNAME", "D"), argument("FullName", "A"), argument("fULLNAME", "B"));
        assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@Type(name = \"D\")\n"));
        assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@Type("));

        code = generateWithTypeArguments(argument("FULLNAME", "D"), argument("fullname", "C"), argument("FullName", "A"));
        assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@Type(name = \"C\")\n"));

        // "fullName" names the field of full_name exactly: it is no fallback tuple of column FULLNAME.
        code = generateWithTypeArguments(argument("FullName", "A"), argument("fullName", "E"));
        assertEquals(List.of("fullName"), fieldsAnnotatedWith(code, "@Type(name = \"E\")\n"));
        assertEquals(List.of("fullname"), fieldsAnnotatedWith(code, "@Type(name = \"A\")\n"));
    }
}
