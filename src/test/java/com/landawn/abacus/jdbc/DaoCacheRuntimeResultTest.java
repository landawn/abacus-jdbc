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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.sql.SQLXML;
import java.sql.Timestamp;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.TimeZone;

import javax.sql.DataSource;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import com.landawn.abacus.annotation.Id;
import com.landawn.abacus.jdbc.annotation.CacheResult;
import com.landawn.abacus.jdbc.annotation.CacheSerialization;
import com.landawn.abacus.jdbc.dao.NonUpdateCrudDao;
import com.landawn.abacus.query.SqlDialect;
import com.landawn.abacus.util.Dataset;
import com.landawn.abacus.util.RowDataset;
import com.landawn.abacus.util.Seid;
import com.landawn.abacus.util.Tuple;
import com.landawn.abacus.util.Tuple.Tuple4;

/** Cache policy for default methods whose declared return type hides the shape of a procedure result or record. */
@Tag("base-test")
class DaoCacheRuntimeResultTest {

    private final Source source = mock(Source.class);
    private final Results dao = JdbcUtil.createDao(Results.class, source, SqlDialect.builder().productInfo(SqlDialect.ProductInfo.of("H2", "2")).build());

    @ParameterizedTest(name = "result {1} of {0} contains a JDBC handle")
    @CsvSource({ "2, 1", "2, 2", "3, 1", "3, 2", "3, 3" })
    void aHandleInAnyResultSetBypassesCachingWithoutTakingOwnership(final int count, final int position) {
        final SQLXML handle = mock(SQLXML.class);
        final var outputs = new Jdbc.OutParamResult(List.of(), Map.of());
        final var rows = new ArrayList<>(List.of(List.<Object> of(1), List.<Object> of(2), List.<Object> of(3)));
        rows.set(position - 1, List.of(Map.of("payload", Optional.of(handle))));
        final Object procedure = count == 2 ? Tuple.of(rows.get(0), rows.get(1), outputs) : Tuple.of(rows.get(0), rows.get(1), rows.get(2), outputs);
        when(source.load()).thenReturn(procedure, "fresh");

        assertSame(procedure, dao.getJson());
        assertEquals("fresh", dao.getJson());
        verify(source, times(2)).load();
        verifyNoInteractions(handle);
    }

    @Test
    void procedureRowsWithResourceValuedIdsAreNeverCached() {
        final SQLXML handle = mock(SQLXML.class);
        final var scalarId = Seid.of("Row").set("id", 1L);
        final var resourceId = Seid.of("Row").set("id", 2L).set("payload", handle);
        final var procedure = Tuple.of(List.of(scalarId, resourceId), new Jdbc.OutParamResult(List.of(), Map.of()));
        when(source.load()).thenReturn(procedure, "fresh");

        assertSame(procedure, dao.getJson());
        assertEquals("fresh", dao.getJson());
        verify(source, times(2)).load();
        verifyNoInteractions(handle);
    }

    @Test
    void jsonRebuildsUntypedProcedureResultsAndOutputValuesOnEachHit() {
        final byte[] payload = { 1, 2 };
        final Calendar calendar = Calendar.getInstance(TimeZone.getTimeZone("Asia/Kathmandu"));
        calendar.setTimeInMillis(123456789);
        final Timestamp stamp = Timestamp.valueOf("2025-01-01 00:00:00.123456789");
        final Dataset table = new RowDataset(List.of("id"), List.of(List.of(17L)));
        final var params = List.of(Jdbc.OutParam.of("payload", Types.VARBINARY), Jdbc.OutParam.of("time", Types.TIMESTAMP));
        final var outputs = new Jdbc.OutParamResult(params, Map.of("payload", payload, "time", calendar));
        final var procedure = Optional.of(Tuple.of(table, List.of(5L), stamp, outputs));
        when(source.load()).thenReturn(procedure);

        assertSame(procedure, dao.getJson());
        payload[0] = 7;
        calendar.clear();
        stamp.setNanos(0);

        for (int i = 0; i < 2; i++) {
            final Optional<?> wrapped = assertInstanceOf(Optional.class, dao.getJson());
            final Tuple4<?, ?, ?, ?> copy = assertInstanceOf(Tuple4.class, wrapped.orElseThrow());
            assertNotSame(table, copy._1);
            assertEquals(17L, (Object) assertInstanceOf(Dataset.class, copy._1).get(0, 0));
            assertEquals(List.of(5L), copy._2);
            final Timestamp copiedStamp = assertInstanceOf(Timestamp.class, copy._3);
            assertEquals(123456789, copiedStamp.getNanos());
            final Jdbc.OutParamResult copiedOutputs = assertInstanceOf(Jdbc.OutParamResult.class, copy._4);
            assertEquals(params, copiedOutputs.getOutParams());
            final byte[] copiedBytes = copiedOutputs.getOutParamValue("payload");
            final Calendar copiedCalendar = copiedOutputs.getOutParamValue("time");
            assertArrayEquals(new byte[] { 1, 2 }, copiedBytes);
            assertEquals(123456789L, copiedCalendar.getTimeInMillis());
            assertEquals("Asia/Kathmandu", copiedCalendar.getTimeZone().getID());

            copiedStamp.setNanos(2);
            copiedBytes[1] = 3;
            copiedCalendar.clear();
        }
        verify(source).load();
    }

    @Test
    void recordAccessorErrorEscapesKryoAndTheSameRecordCanBeRetried() {
        final var labels = new ArrayList<String>();
        final var row = new LabeledRow(labels);
        when(source.load()).thenReturn(row);

        final AssertionError failure = assertThrows(AssertionError.class, dao::getKryo);
        assertEquals("labels unavailable", failure.getMessage());

        labels.add("ready");
        assertSame(row, dao.getKryo());
        labels.clear();
        assertEquals(List.of("ready"), assertInstanceOf(LabeledRow.class, dao.getKryo()).labels());
        verify(source, times(2)).load();
    }

    private interface Source extends DataSource {
        Object load();
    }

    public interface Results extends NonUpdateCrudDao<Row, Long, Results> {
        @CacheResult(serialization = CacheSerialization.JSON)
        default Object getJson() {
            return ((Source) dataSource()).load();
        }

        @CacheResult(serialization = CacheSerialization.KRYO)
        default Object getKryo() {
            return ((Source) dataSource()).load();
        }
    }

    public static class Row {
        @Id
        public Long id;
    }

    private record LabeledRow(List<String> labels) {
        @Override
        public List<String> labels() {
            if (labels.isEmpty()) {
                throw new AssertionError("labels unavailable");
            }

            return labels;
        }
    }
}
