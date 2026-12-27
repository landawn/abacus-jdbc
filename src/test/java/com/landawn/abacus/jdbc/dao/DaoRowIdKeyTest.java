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
package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

import com.landawn.abacus.parser.ParserUtil;
import com.landawn.abacus.parser.ParserUtil.PropInfo;

import lombok.Data;

@Tag("2025")
class DaoRowIdKeyTest {

    @Test
    void scalarRowKeysMatchNormalizedProjectionKeysIncludingNull() {
        final Row row = new Row();
        final PropInfo[] properties = { ParserUtil.getBeanInfo(Row.class).getPropInfo("number") };
        assertNull(DaoUtil.rowIdKey(row, properties));

        row.setNumber(new AtomicInteger(42));
        final Object key = DaoUtil.rowIdKey(row, properties);
        row.getNumber().incrementAndGet();

        assertEquals(DaoUtil.mappedIdKey(new Object[] { 42 }), key);
        assertEquals(43, DaoUtil.rowIdKey(row, properties));
    }

    @Test
    void arrayIdMatchesByContentAndRemainsDistinctFromTwoScalarColumns() {
        final Row row = new Row();
        final PropInfo[] properties = { ParserUtil.getBeanInfo(Row.class).getPropInfo("token") };
        row.setToken(new String[] { "a", "b" });
        final Object key = DaoUtil.rowIdKey(row, properties);
        final Object projected = DaoUtil.mappedIdKey(new Object[] { new String[] { "a", "b" } });

        assertEquals(projected, key);
        assertEquals(projected.hashCode(), key.hashCode());
        assertSame(row.getToken(), DaoUtil.matchValue(key, 0));
        assertNotEquals(DaoUtil.mappedIdKey(new Object[] { "a", "b" }), key);
    }

    @Data
    public static class Row {
        private AtomicInteger number;
        private String[] token;
    }
}
