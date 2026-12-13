package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.lang.reflect.Method;
import java.util.List;
import java.util.stream.Stream;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;

import com.landawn.abacus.util.Tuple.Tuple2;

class JdbcCodeGenerationFieldParsingTest extends JdbcCodeGenerationUtilTestSupport {

    @ParameterizedTest
    @MethodSource("constructorExclusionCases")
    void generatedConstructorReflectsTheAdditionalFields(final String source, final boolean omitConstructor) {
        final JdbcCodeGenerationUtil.EntityCodeConfig config = JdbcCodeGenerationUtil.EntityCodeConfig.builder()
                .excludedFields(List.of("id", "created_at", "status"))
                .generateBuilder(true)
                .additionalClassBodySource(source)
                .build();

        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet, config);
        assertEquals(omitConstructor, !code.contains("@AllArgsConstructor"), code);
    }

    private static Stream<Arguments> constructorExclusionCases() {
        return Stream.of(Arguments.of("\n \n", true), Arguments.of(";", true), Arguments.of("int unfinished", false),
                Arguments.of("private final String x;", false),
                // Comments are ignored, also when they span lines or hold an '@' (a javadoc tag); they used to reject the body.
                Arguments.of("private static final long version = 1L; /* note */", true),
                Arguments.of("/** Version. @since 1 */\nprivate static final long version = 1L;", true),
                Arguments.of("/**\n * Version.\n */\nprivate static final long version = 1L;", true),
                Arguments.of("/* header\r\n */ private static final long version = 1L; // trailing", true),
                Arguments.of("private static final long version = 1L; /* starts\n private String ghost;\n */", true),
                // A field after a comment or a text block still counts.
                Arguments.of("/* header\n */ private String note;", false), Arguments.of("/* a */ private String note; /* b */", false),
                Arguments.of("private static final String S = \"\"\"\n  x\n  \"\"\"; private String note;", false),
                // A constant initialized by a text block is checked through its ';', whatever the text block holds; its opening
                // line, which does not end with ';', rejected it (Lombok then generated two no-argument constructors).
                Arguments.of("private static final String SQL = \"\"\"\n  SELECT * FROM t\n  \"\"\";", true),
                Arguments.of("private final String note = \"\"\"\r\n  @Deprecated { private int ghost; } \\\"\"\"\r\n  \"\"\"; // c", true),
                Arguments.of("private static final String A = \"\"\"\r  a\r  \"\"\", B = \"b\"; private static final long V = 1L;", true),
                // An initializer may continue on the next line after a text block.
                Arguments.of("// \"\"\"\nprivate static final String Q = \"\\\"\\\"\\\"\"; /* \"\"\" */", true),
                Arguments.of("private static final String S = \"\"\"\n  x\n  \"\"\"\n  .strip();", true),
                Arguments.of("/** doc */ @Deprecated private static final long version = 1L;", true),
                // An '@' or a brace inside a string or character literal is neither an annotation nor a body; such a
                // constant kept @AllArgsConstructor (two no-argument constructors when every column is excluded).
                Arguments.of("public static final String ADMIN = \"admin@example.com\";", true),
                Arguments.of("public static final String TEMPLATE = \"{}\", OPEN = \"\\\"{\"; private static final char AT = '@', CLOSE = '}';", true),
                // Annotations, array initializers and lambda bodies do not turn constants into instance fields.
                Arguments.of("public static final String ADMIN = \"admin@example.com\"; @Deprecated private static final int N = 1;", true),
                Arguments.of("private static final String[] NAMES = { \"a\" };", true), Arguments.of("private static final Runnable R = () -> { };", true));
    }

    // BUG FIX: of a line that begins inside a text block, the code after the end of the text block's statement was dropped
    // too, so a declaration there got no java.util import and no copy() assignment (code after a block comment was kept).
    @Test
    void getSourceCodeLines_keepsCodeAfterTheStatementOfATextBlock() throws Exception {
        assertEquals(List.of("private String t = \"\"\"", "  private List<String> tags;", "private int after;"),
                sourceCodeLines("private String t = \"\"\"\n  a; b \\\"\"\"\n  \"\"\".strip(); private List<String> tags;\nprivate int after;"));
        // A statement that continues on the next line returns nothing of the closing line; the next line is returned as code.
        assertEquals(List.of("x = \"\"\"", " .strip(); private int y;"), sourceCodeLines("x = \"\"\"\n a\n \"\"\"\n .strip(); private int y;"));
        // A text block opened in the code returned after the statement is followed as any other.
        assertEquals(List.of("a = \"\"\"", "  private String b = \"\"\"", "  private int c;"),
                sourceCodeLines("a = \"\"\"\n x\n \"\"\"; private String b = \"\"\"\n y\n \"\"\"; private int c;"));
    }

    // BUG FIX: only a ';' at the brace depth the closing line began at ended the text block's statement, so the code after a
    // statement that ends further out (closing an array initializer, an anonymous class or a lambda body) was dropped: the
    // declaration there got no java.util import, and the generated source did not compile.
    @Test
    void getSourceCodeLines_keepsCodeAfterATextBlockStatementEndingAtALowerDepth() throws Exception {
        final String arrayInitializer = "private static final String[] A = {\"\"\"\n x\n \"\"\"}; private List<String> tags;";
        assertEquals(List.of("private static final String[] A = {\"\"\"", "  private List<String> tags;"), sourceCodeLines(arrayInitializer));
        assertEquals(List.of("private static final String[] A = {\"\"\"", "  private List<String> tags;"), sourceCodeLines(arrayInitializer, true));

        // The code after the statement's own ';' is returned as well (members of the body need imports too); with
        // topLevelOnly, only the code after the top-level ';'.
        final String anonymousClass = "private Runnable r = new Runnable() {\n public void run() { String s = \"\"\"\n x\n \"\"\"; } }; private Set<String> s;";
        assertEquals(List.of("private Runnable r = new Runnable() {", " public void run() { String s = \"\"\"", "  } }; private Set<String> s;",
                "  private Set<String> s;"), sourceCodeLines(anonymousClass));
        assertEquals(List.of("private Runnable r = new Runnable() {", "  private Set<String> s;"), sourceCodeLines(anonymousClass, true));

        final String lambda = "private Runnable r = () -> { run(\"\"\"\n x\n \"\"\"); run(); }; private Map<String, String> m; int n;";
        assertEquals(List.of("private Runnable r = () -> { run(\"\"\"", "  run(); }; private Map<String, String> m; int n;",
                "  private Map<String, String> m; int n;"), sourceCodeLines(lambda));
        assertEquals(List.of("private Runnable r = () -> { run(\"\"\"", "  private Map<String, String> m; int n;"), sourceCodeLines(lambda, true));

        // With topLevelOnly, a text block's statement inside a nested type that stays open on the line yields nothing.
        assertEquals(List.of("class C {", "private int x;"), sourceCodeLines("class C {\n String s = \"\"\"\n x\n \"\"\"; int y;\n}\nprivate int x;", true));
    }

    // A '\r' alone ends a line, as in Java source; every other test uses "\r\n" or "\n".
    @Test
    void getSourceCodeLines_splitsAtCarriageReturnsAlone() throws Exception {
        assertEquals(List.of("// c", "private List<String> a;", "private int b;"), sourceCodeLines("// c\rprivate List<String> a;\rprivate int b;"));
        assertEquals(List.of("/* c", "  private List<String> a;"), sourceCodeLines("/* c\r */ private List<String> a;"));
        assertEquals(List.of("s = \"\"\"", "  private List<String> a;"), sourceCodeLines("s = \"\"\"\r x\r \"\"\"; private List<String> a;"));
    }

    private static List<String> sourceCodeLines(final String source) throws Exception {
        return sourceCodeLines(source, false);
    }

    @SuppressWarnings("unchecked")
    private static List<String> sourceCodeLines(final String source, final boolean topLevelOnly) throws Exception {
        final Method method = JdbcCodeGenerationUtil.class.getDeclaredMethod("getSourceCodeLines", String.class, boolean.class);
        method.setAccessible(true);
        return (List<String>) method.invoke(null, source, topLevelOnly);
    }

    @Test
    void splitJavaFieldDeclarations_ignoresSemicolonsInCommentsAndLiterals() throws Exception {
        final Method method = JdbcCodeGenerationUtil.class.getDeclaredMethod("splitJavaFieldDeclarations", String.class);
        method.setAccessible(true);
        final String source = "a = \"x;\\\"y\"; /* ; */ b = 'c';";

        @SuppressWarnings("unchecked")
        final List<String> declarations = (List<String>) method.invoke(null, source);

        assertEquals(2, declarations.size());
        assertEquals("a = \"x;\\\"y\"", declarations.get(0));
        assertEquals("/* ; */ b = 'c'", declarations.get(1));
    }

    @Test
    void isGenericTypeArgumentStart_rejectsMissingOrInvalidTypeNames() throws Exception {
        assertFalse(invokeGenericTypePredicate("<", 0));
        assertFalse(invokeGenericTypePredicate("1 < 2", 2));
    }

    @Test
    void isGenericTypeArgumentStart_handlesQualifiedNamesAndNestedArguments() throws Exception {
        assertFalse(invokeGenericTypePredicate(" a . b <C>", " a . b <C>".indexOf('<')));
        assertTrue(invokeGenericTypePredicate("Type<A<B>, B>  ::method", "Type<A<B>, B>  ::method".indexOf('<')));
    }

    // BUG FIX: the type arguments of a class instance creation with a type annotation, constructor type arguments or a
    // parameterized qualifier were taken for less-than comparisons, so their comma split the declaration (IAE for valid Java).
    @ParameterizedTest
    @MethodSource("instanceCreationDeclarations")
    void parseAdditionalFieldDeclaration_keepsTypeArgumentsOfInstanceCreations(final String declaration, final List<String> expectedFieldNames)
            throws Exception {
        final Method method = JdbcCodeGenerationUtil.class.getDeclaredMethod("parseAdditionalFieldDeclaration", String.class);
        method.setAccessible(true);

        @SuppressWarnings("unchecked")
        final List<Tuple2<String, String>> fields = (List<Tuple2<String, String>>) method.invoke(null, declaration);

        assertEquals(expectedFieldNames, fields.stream().map(it -> it._2).toList());
        assertTrue(fields.stream().allMatch(it -> it._1.equals(fields.get(0)._1)));
    }

    private static Stream<Arguments> instanceCreationDeclarations() {
        return Stream.of(Arguments.of("private Map<String, Integer> m = new @NonNull HashMap<String, Integer>(), n = null", List.of("m", "n")),
                Arguments.of("private Map<String, Integer> m = new java.util.@Size(max = 3) HashMap<String, Integer>(), n", List.of("m", "n")),
                Arguments.of("private Map<String, Integer> m = new @a.b.NonNull @Size(max = 3)HashMap<String, Integer>()", List.of("m")),
                Arguments.of("private Gen g = new <String, Integer>Gen(), h = null", List.of("g", "h")),
                Arguments.of("private Object o = new Outer<String, Long>.Inner<String, Integer>(), p", List.of("o", "p")),
                Arguments.of("private Object o = new Outer<String, Long> . Inner<String, Integer>(), p", List.of("o", "p")),
                Arguments.of("private Gen<String, Integer> g = new <Long> Gen<String, Integer>(), h = null", List.of("g", "h")),
                Arguments.of("private Object o = new Outer<String>. @NonNull Inner<String, Integer>()", List.of("o")),
                Arguments.of("private Object o = outer.new @NonNull Inner<String, Integer>()", List.of("o")),
                // Annotation elements are expressions and literals. Their delimiters never split a declarator.
                Arguments.of("Map<@Flag(value = 2 > 1) String, Long> first = null, last", List.of("first", "last")),
                Arguments.of("String first @Text(\")\") [] = new String[0], last @Flag(1 < 2) []", List.of("first", "last")),
                Arguments.of("Object a = new @Text(\")\") Outer<@Flag(1 < 2) String>.Inner<String, Long>(), b", List.of("a", "b")),
                Arguments.of("String a = \"@Flag(1 < 2)\", b = \"(x), @Tag\"", List.of("a", "b")),
                Arguments.of("Object a = new " + Character.toString(0x10400) + "1<Integer, String>(), b", List.of("a", "b")),
                // Comparisons are still split as before.
                Arguments.of("private boolean a = x < y, b = y > x", List.of("a", "b")),
                Arguments.of("private boolean a = f(x) < y, b = y > x", List.of("a", "b")));
    }

    // BUG FIX: the numeric-literal check before an explicit generic-method call's '.' counted '_' as a digit, so the class
    // name "_1" in "_1.<String, Integer>of()" was taken for a numeric literal: its type arguments were read as comparisons,
    // and their comma split the declaration. A numeric literal starts with a digit.
    @Test
    void parseAdditionalFieldDeclaration_keepsTypeArgumentsOfAGenericCallOnAnUnderscoreDigitClassName() throws Exception {
        final Method method = JdbcCodeGenerationUtil.class.getDeclaredMethod("parseAdditionalFieldDeclaration", String.class);
        method.setAccessible(true);

        @SuppressWarnings("unchecked")
        final List<Tuple2<String, String>> fields = (List<Tuple2<String, String>>) method.invoke(null,
                "private Map<String, Integer> m = _1.<String, Integer>of(), n = null");

        assertEquals(List.of("m", "n"), fields.stream().map(it -> it._2).toList());

        assertTrue(invokeGenericTypePredicate("_1.<String>of()", 3));
        assertTrue(invokeGenericTypePredicate("__1_2.<String>of()", 6));
        // Numeric literals before the '.' are still recognized, also with underscores between digits.
        assertFalse(invokeGenericTypePredicate("1. <x", 3));
        assertFalse(invokeGenericTypePredicate("1_000. <x", 7));
    }

    // BUG FIX (false rejection): the type arguments of a method reference ("Gen::<String, Integer>of") and the type
    // arguments of an array constructor reference, which the array dimensions separate from the "::"
    // ("Map<?, ?>[]::new"), were taken for less-than comparisons, so their comma split the declaration (IAE for valid Java).
    @ParameterizedTest
    @MethodSource("methodReferenceDeclarations")
    void parseAdditionalFieldDeclaration_keepsTypeArgumentsOfMethodReferences(final String declaration, final List<String> expectedFieldNames)
            throws Exception {
        final Method method = JdbcCodeGenerationUtil.class.getDeclaredMethod("parseAdditionalFieldDeclaration", String.class);
        method.setAccessible(true);

        @SuppressWarnings("unchecked")
        final List<Tuple2<String, String>> fields = (List<Tuple2<String, String>>) method.invoke(null, declaration);

        assertEquals(expectedFieldNames, fields.stream().map(it -> it._2).toList());
        assertTrue(fields.stream().allMatch(it -> it._1.equals(fields.get(0)._1)));
    }

    private static Stream<Arguments> methodReferenceDeclarations() {
        return Stream.of(Arguments.of("java.util.function.Supplier<Object> s = Gen::<String, Integer>of", List.of("s")),
                Arguments.of("java.util.function.Supplier<Object> s = Gen :: <String, Integer> of, t = null", List.of("s", "t")),
                Arguments.of("java.util.function.Supplier<Object> s = this::<String, Integer>make, t = Gen<Long, Long>::<String, Integer>new",
                        List.of("s", "t")),
                Arguments.of("java.util.function.IntFunction<java.util.Map<?, ?>[]> af = java.util.Map<?, ?>[]::new", List.of("af")),
                Arguments.of("java.util.function.IntFunction<java.util.Map<?, ?>[]> af = java.util.Map<?, ?>[]::new, ag = null", List.of("af", "ag")),
                Arguments.of("java.util.function.IntFunction<Map<?, ?>[][]> af = Map<?, ?> [] [ ] :: new, ag", List.of("af", "ag")),
                Arguments.of("java.util.function.IntFunction<Map<?, ?>[][]> af = Map<?, ?> @NonNull [] @Size(max = 3) []::new, ag", List.of("af", "ag")),
                Arguments.of("Object af = Map<@Flag(1 < 2) ?, ?> @Text(\")\") []::new, ag", List.of("af", "ag")),
                // Comparisons are still split as before, also next to an array access or a method reference.
                Arguments.of("boolean a = x < y, b = y > x", List.of("a", "b")),
                Arguments.of("boolean a = x < y, b = y > z[0], c = Objects::isNull == null", List.of("a", "b", "c")),
                Arguments.of("boolean a = x < y[0], b = y[1] > x", List.of("a", "b")),
                Arguments.of("java.util.function.Supplier<Object> s = a < b ? Gen::of : Gen::<String, Integer>of, t = c > d ? null : s", List.of("s", "t")));
    }

    @Test
    void isGenericTypeArgumentStart_recognizesMethodReferenceTypeArguments() throws Exception {
        assertTrue(invokeGenericTypePredicate("Gen::<String, Integer>of", "Gen::<String, Integer>of".indexOf('<')));
        assertTrue(invokeGenericTypePredicate("Gen :: <String>of", "Gen :: <String>of".indexOf('<')));
        assertTrue(invokeGenericTypePredicate("Map<?, ?>[]::new", 3));
        assertTrue(invokeGenericTypePredicate("Map<?, ?> [ ] @A(1) [] :: new", 3));
        // Not an array type followed by "::": an index expression, an unclosed dimension, or a ternary's ':'.
        assertFalse(invokeGenericTypePredicate("a < b, c > [0]::new", 2));
        assertFalse(invokeGenericTypePredicate("a < b, c > d[0]", 2));
        assertFalse(invokeGenericTypePredicate("a < b, c > [", 2));
        assertFalse(invokeGenericTypePredicate("x ? y : z < w, c > d", "x ? y : z < w, c > d".indexOf('<')));
        assertFalse(invokeGenericTypePredicate("x ? y :< w", "x ? y :< w".indexOf('<')));
    }

    private static boolean invokeGenericTypePredicate(final String source, final int index) throws Exception {
        final Method method = JdbcCodeGenerationUtil.class.getDeclaredMethod("isGenericTypeArgumentStart", String.class, int.class);
        method.setAccessible(true);
        return (boolean) method.invoke(null, source, index);
    }
}
