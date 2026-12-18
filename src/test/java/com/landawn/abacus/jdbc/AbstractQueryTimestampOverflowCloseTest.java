package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;

import java.sql.Timestamp;
import java.time.Instant;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.type.Type;

/**
 * Pins the documented cleanup split for a value outside the range of {@link Timestamp}: the direct {@code setTimestamp}
 * setters close the query, while the type-driven {@code setObject} / {@code setParameters} bindings leave it open.
 */
class AbstractQueryTimestampOverflowCloseTest extends AbstractQueryTestSupport {

    // One second past the largest instant a java.sql.Timestamp can represent (Long.MAX_VALUE milliseconds).
    private static final Instant TOO_LATE = Instant.ofEpochSecond(Long.MAX_VALUE / 1000 + 1);

    @Test
    void directSetTimestampClosesTheQuery() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> query.setTimestamp(1, TOO_LATE));

        assertTrue(query.isClosed);
        verify(preparedStatement, never()).setTimestamp(anyInt(), any(Timestamp.class));
    }

    @Test
    void setObjectLeavesTheQueryOpen() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> query.setObject(1, TOO_LATE));
        assertFalse(query.isClosed);

        assertThrows(IllegalArgumentException.class, () -> query.setObject(1, TOO_LATE, Type.of(Instant.class)));
        assertFalse(query.isClosed);
    }

    @Test
    void positionalSetParametersLeavesTheQueryOpen() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> query.setParameters("a", 1, TOO_LATE));
        assertFalse(query.isClosed);

        assertThrows(IllegalArgumentException.class, () -> query.setParameters(new Instant[] { TOO_LATE }));
        assertFalse(query.isClosed);
    }
}
