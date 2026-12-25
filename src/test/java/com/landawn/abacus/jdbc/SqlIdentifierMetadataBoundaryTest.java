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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.DatabaseMetaData;
import java.sql.SQLException;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.mockito.Answers;

import com.landawn.abacus.query.SqlDialect.ProductInfo;

@Tag("base-test")
class SqlIdentifierMetadataBoundaryTest {

    @Test
    void catalogLookupSkipsDriverWhenCaseCorrectionCannotApply() throws SQLException {
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);

        assertNull(SqlIdentifierUtil.metadataCatalog(metadata, null, "current"));
        assertEquals("catalog", SqlIdentifierUtil.metadataCatalog(metadata, "catalog", null));
        assertEquals("catalog", SqlIdentifierUtil.metadataCatalog(metadata, "catalog", "catalog"));
        assertEquals("catalog", SqlIdentifierUtil.metadataCatalog(metadata, "catalog", "different"));
        verifyNoInteractions(metadata);
    }

    @Test
    void lowerCaseFoldingSkipsDelimitedPartsAndFixesTheLookupSpelling() throws SQLException {
        final DatabaseMetaData metadata = mock(DatabaseMetaData.class);
        final var name = SqlIdentifierUtil.parseQualifiedName("Sales.\"Month.End\".LineItems", "table");

        assertFalse(name.foldUnquotedParts(metadata));
        assertArrayEquals(new boolean[] { false, true, false }, name.exact());
        assertArrayEquals(new String[] { "Sales", "Month.End", "LineItems" }, name.parts());

        when(metadata.storesLowerCaseIdentifiers()).thenReturn(true);
        assertTrue(name.foldUnquotedParts(metadata));
        assertArrayEquals(new String[] { "sales", "Month.End", "lineitems" }, name.parts());
        assertArrayEquals(new boolean[] { true, true, true }, name.exact());

        final DatabaseMetaData other = mock(DatabaseMetaData.class);
        assertFalse(name.foldUnquotedParts(other));
        verifyNoInteractions(other);
    }

    @Test
    void missingNamesHaveNoExplicitDelimitersEvenWhenPartsAreRequested() {
        assertArrayEquals(new boolean[3], SqlIdentifierUtil.explicitlyDelimitedIdentifierParts(null, 3));
        assertArrayEquals(new boolean[2], SqlIdentifierUtil.explicitlyDelimitedIdentifierParts("  ", 2));
    }

    @Test
    void trimmingAColumnNameCannotBypassTheQuotingPolicy() {
        final ProductInfo sqlServer = ProductInfo.of("Microsoft SQL Server", "16");
        assertEquals("Owner_Id", SqlIdentifierUtil.renderColumnName("  Owner_Id  ", sqlServer));
        assertThrows(IllegalArgumentException.class, () -> SqlIdentifierUtil.renderColumnName("  OrDeR  ", sqlServer));

        try (var policy = mockStatic(SqlIdentifierUtil.class, Answers.CALLS_REAL_METHODS)) {
            policy.when(SqlIdentifierUtil::isIdentifierQuotingEnabled).thenReturn(true);
            assertEquals("[OrDeR]", SqlIdentifierUtil.renderColumnName("  OrDeR  ", sqlServer));
            assertEquals("[a]]b]", SqlIdentifierUtil.renderColumnName("  \"a]b\"  ", sqlServer));
        }
    }
}
