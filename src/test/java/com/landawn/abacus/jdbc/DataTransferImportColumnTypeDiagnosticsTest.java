package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.type.Type;
import com.landawn.abacus.util.ImmutableList;

/**
 * Checks which diagnostic a type-override map gets when a key is wrong in more than one way. An unknown key is reported as
 * "not a column" before a null type is reported, whatever the number of entries in the map.
 */
@SuppressWarnings("rawtypes")
class DataTransferImportColumnTypeDiagnosticsTest extends DataTransferUtilTestSupport {

    @BeforeEach
    void stubDatasetColumns() {
        when(mockDataset.columnNames()).thenReturn(ImmutableList.wrap(List.of("id", "name")));
    }

    private IllegalArgumentException importFailure(final Map<String, Type> typeMap) {
        return assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importData(mockDataset, mockPreparedStatement, typeMap));
    }

    private IllegalArgumentException builderFailure(final Map<String, Type> typeMap) {
        return assertThrows(IllegalArgumentException.class, () -> DataTransferUtil.importFrom(mockDataset).columnTypes(typeMap).to(mockPreparedStatement));
    }

    @Test
    void multiEntryMap_unknownKeyMappedToNull_isReportedAsNotAColumn() {
        final Map<String, Type> typeMap = new LinkedHashMap<>();
        typeMap.put("id", Type.of(Long.class));
        typeMap.put("nmae", null);

        final IllegalArgumentException direct = importFailure(typeMap);
        assertTrue(direct.getMessage().startsWith("[nmae] are not columns of the dataset"), direct.getMessage());

        final IllegalArgumentException builder = builderFailure(typeMap);
        assertTrue(builder.getMessage().startsWith("[nmae] are not columns of the dataset"), builder.getMessage());

        verifyNoInteractions(mockPreparedStatement);
    }

    @Test
    void multiEntryMap_unknownKeyAfterANullTypedColumn_isReportedAsNotAColumn() {
        final Map<String, Type> typeMap = new LinkedHashMap<>();
        typeMap.put("id", null);
        typeMap.put("missing", Type.of(String.class));

        final IllegalArgumentException ex = importFailure(typeMap);
        assertTrue(ex.getMessage().startsWith("[missing] are not columns of the dataset"), ex.getMessage());
        verifyNoInteractions(mockPreparedStatement);
    }

    @Test
    void singleEntryMap_unknownKeyMappedToNull_isReportedAsNotAColumn() {
        final Map<String, Type> typeMap = Collections.singletonMap("nmae", null);

        final IllegalArgumentException ex = importFailure(typeMap);
        assertTrue(ex.getMessage().startsWith("[nmae] are not columns of the dataset"), ex.getMessage());
        verifyNoInteractions(mockPreparedStatement);
    }

    @Test
    void multiEntryMap_knownColumnMappedToNull_isReportedAsMissingType() {
        final Map<String, Type> typeMap = new LinkedHashMap<>();
        typeMap.put("id", Type.of(Long.class));
        typeMap.put("name", null);

        final IllegalArgumentException direct = importFailure(typeMap);
        assertEquals("No Type is specified for dataset column 'name'", direct.getMessage());

        final IllegalArgumentException builder = builderFailure(typeMap);
        assertEquals("No Type is specified for dataset column 'name'", builder.getMessage());

        verifyNoInteractions(mockPreparedStatement);
    }

    @Test
    void multiEntryMap_severalNullTypes_reportsTheFirstInRequestOrder() {
        final Map<String, Type> typeMap = new LinkedHashMap<>();
        typeMap.put("name", null);
        typeMap.put("id", null);

        final IllegalArgumentException ex = importFailure(typeMap);
        assertEquals("No Type is specified for dataset column 'name'", ex.getMessage());
        verifyNoInteractions(mockPreparedStatement);
    }

    @Test
    void multiEntryMap_allKeysKnownAndTyped_bindsWithTheOverrides() throws Exception {
        when(mockDataset.size()).thenReturn(1);
        when(mockDataset.get(0, 0)).thenReturn(7L);
        when(mockDataset.get(0, 1)).thenReturn("Alice");
        when(mockPreparedStatement.executeBatch()).thenReturn(new int[] { 1 });

        final Map<String, Type> typeMap = new LinkedHashMap<>();
        typeMap.put("name", Type.of(String.class));
        typeMap.put("id", Type.of(Long.class));

        assertEquals(1, DataTransferUtil.importData(mockDataset, mockPreparedStatement, typeMap));
        verify(mockPreparedStatement).setLong(1, 7L);
        verify(mockPreparedStatement).setString(2, "Alice");
    }
}
