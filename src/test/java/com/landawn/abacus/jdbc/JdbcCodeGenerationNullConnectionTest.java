package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.sql.SQLException;
import java.util.List;
import java.util.function.Function;

import javax.sql.DataSource;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.landawn.abacus.TestBase;

/**
 * A {@code DataSource} that returns a {@code null} connection is rejected with an {@link IllegalArgumentException} by every
 * generator that obtains its own connection, instead of a {@code NullPointerException} from the generator.
 */
class JdbcCodeGenerationNullConnectionTest extends TestBase {

    private static final List<Function<DataSource, String>> GENERATORS = List.of( //
            ds -> JdbcCodeGenerationUtil.generateEntityClass(ds, "account"), //
            ds -> JdbcCodeGenerationUtil.generateEntityClassByQuery(ds, "Account", "SELECT * FROM account"), //
            ds -> JdbcCodeGenerationUtil.generateSelectSql(ds, "account"), //
            ds -> JdbcCodeGenerationUtil.generateInsertSql(ds, "account"), //
            ds -> JdbcCodeGenerationUtil.generateNamedInsertSql(ds, "account"), //
            ds -> JdbcCodeGenerationUtil.generateUpdateSql(ds, "account"), //
            ds -> JdbcCodeGenerationUtil.generateUpdateSql(ds, "account", "id"), //
            ds -> JdbcCodeGenerationUtil.generateNamedUpdateSql(ds, "account"), //
            ds -> JdbcCodeGenerationUtil.generateNamedUpdateSql(ds, "account", "id"));

    @ParameterizedTest
    @ValueSource(ints = { 0, 1, 2, 3, 4, 5, 6, 7, 8 })
    void aNullConnectionIsRejectedWithIllegalArgumentException(final int generator) throws SQLException {
        final DataSource ds = mock(DataSource.class);
        when(ds.getConnection()).thenReturn(null);

        final IllegalArgumentException e = assertThrows(IllegalArgumentException.class, () -> GENERATORS.get(generator).apply(ds));
        assertEquals("The data source returned a null connection", e.getMessage());
    }
}
