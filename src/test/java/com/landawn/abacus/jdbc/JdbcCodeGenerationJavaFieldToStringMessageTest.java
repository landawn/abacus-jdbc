package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.SQLException;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.jdbc.JdbcCodeGenerationUtil.EntityCodeConfig;

/**
 * The rejection of a field named {@code java} names the generated calls it breaks. When the additional body declares
 * {@code equals} and {@code hashCode}, only the {@code toString} Lombok's {@code @Data} generates breaks, through
 * {@code java.util.Arrays.toString(...)}; the message named the {@code equals}/{@code hashCode} calls
 * ({@code java.lang.Double.compare(...)}, {@code java.util.Arrays.equals(...)}) Lombok does not generate then.
 */
class JdbcCodeGenerationJavaFieldToStringMessageTest extends JdbcCodeGenerationUtilTestSupport {

    @BeforeEach
    void setUpMetadata() throws SQLException {
        setupFullGenerateEntityClassMock();
    }

    private IllegalArgumentException reject(final String body) {
        return assertThrows(IllegalArgumentException.class, () -> JdbcCodeGenerationUtil.generateEntityClass("order_history", resultSet,
                EntityCodeConfig.builder().className("OrderHistory").additionalClassBodySource(body).build()));
    }

    @Test
    void aToStringOnlyBreakNamesTheToStringCalls() {
        final IllegalArgumentException failure = reject(
                "public boolean equals(Object o) { return o == this; }\npublic int hashCode() { return 1; }\nprivate int java;\nprivate int[] values;");

        assertTrue(failure.getMessage()
                .contains("Lombok @Data generates for additional field 'values' of type 'int[]'"
                        + " (such as java.util.Arrays.toString(...) or java.util.Arrays.deepToString(...))"),
                failure.getMessage());
    }

    @Test
    void anEqualsBreakStillNamesTheEqualsCalls() {
        final IllegalArgumentException failure = reject("private int java;\nprivate double ratio;");

        assertTrue(failure.getMessage()
                .contains("Lombok @Data generates for additional field 'ratio' of type 'double'"
                        + " (such as java.lang.Double.compare(...) or java.util.Arrays.equals(...))"),
                failure.getMessage());
    }
}
