package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;

/**
 * The type arguments of a {@code final} type pattern in a field initializer were read as comparisons, so their comma split
 * the declaration: a single-line declaration was rejected, and one spanning lines got no {@code copy()} assignment.
 */
class JdbcCodeGenerationInstanceofPatternTest extends JdbcCodeGenerationUtilTestSupport {

    @BeforeEach
    void setUpMetadata() throws SQLException {
        setupFullGenerateEntityClassMock();
    }

    @ParameterizedTest
    @ValueSource(strings = { "private boolean first = SOURCE instanceof final Map<?, ?> m && m.isEmpty(), second;",
            "private boolean first = SOURCE instanceof final @Marker(1) Map<?, ?> m && m.isEmpty(), second;",
            "private boolean first = SOURCE instanceof final java.util.Map<?, ?> m\n    && m.isEmpty(), second;",
            // Without "final" the pattern was already recognized.
            "private boolean first = SOURCE instanceof Map<?, ?> m && m.isEmpty(), second;" })
    void typePatternKeepsItsTypeArguments(final String declaration) {
        final String code = JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder().generateCopyMethod(true).additionalClassBodySource(declaration).build());

        final String copyMethod = code.substring(code.indexOf(" copy()"));
        assertTrue(copyMethod.contains("copy.first = this.first;"), code);
        assertTrue(copyMethod.contains("copy.second = this.second;"), code);
        assertEquals(1, code.split("copy\\.second", -1).length - 1, code);
    }
}
