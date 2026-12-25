package com.landawn.abacus.jdbc.dao;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.fail;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

@Tag("base-test")
class DaoForwardedSelectionObserverTest {

    @Test
    void reentrantListCallsClaimTheirOwnSelectionOnce() {
        final Object proxy = new Object();
        final List<Selection> reports = new ArrayList<>();
        final Object outer = DaoUtil.observeForwardedArgument(proxy, (columns, after) -> reports.add(new Selection("outer", columns, after)));
        try {
            final Object inner = DaoUtil.observeForwardedArgument(proxy, (columns, after) -> reports.add(new Selection("inner", columns, after)));
            try {
                assertNull(DaoUtil.claimForwardedArgumentObserver(proxy, "ItemDao.findFirst"));
                final Object innerCall = DaoUtil.claimForwardedArgumentObserver(proxy, "ItemDao.list");
                assertSame(inner, innerCall);
                DaoUtil.reportForwardedArgument(innerCall, List.of("name"), false);
            } finally {
                DaoUtil.stopObservingForwardedArgument(inner);
            }

            final Object outerCall = DaoUtil.claimForwardedArgumentObserver(proxy, "ItemDao.list");
            assertSame(outer, outerCall);
            assertNull(DaoUtil.claimForwardedArgumentObserver(proxy, "ItemDao.list"));
            DaoUtil.reportForwardedArgument(outerCall, List.of("id", "name"), true);
        } finally {
            DaoUtil.stopObservingForwardedArgument(outer);
        }

        assertEquals(List.of(new Selection("inner", List.of("name"), false), new Selection("outer", List.of("id", "name"), true)), reports);
    }

    @Test
    void abandoningANestedCallPreservesTheObservationForAnEqualButDistinctProxy() {
        final Proxy outer = new Proxy("items");
        final Proxy inner = new Proxy("items");
        final List<Selection> reports = new ArrayList<>();
        final Object pending = DaoUtil.observeForwardedArgument(outer, (columns, after) -> reports.add(new Selection("outer", columns, after)));
        try {
            final Object abandoned = DaoUtil.observeForwardedArgument(inner, (columns, after) -> fail("nested call was never dispatched"));
            try {
                final Object unrelated = DaoUtil.claimForwardedArgumentObserver(outer, "ItemDao.list");
                assertNull(unrelated);
                DaoUtil.reportForwardedArgument(unrelated, List.of("wrong"), true);
            } finally {
                DaoUtil.stopObservingForwardedArgument(abandoned);
            }
            assertNull(DaoUtil.claimForwardedArgumentObserver(inner, "ItemDao.list"));
            DaoUtil.reportForwardedArgument(DaoUtil.claimForwardedArgumentObserver(outer, "ItemDao.list"), null, false);
        } finally {
            DaoUtil.stopObservingForwardedArgument(pending);
        }

        assertEquals(List.of(new Selection("outer", null, false)), reports);
    }

    private record Proxy(String table) {
    }

    private record Selection(String caller, Object columns, boolean afterInvoke) {
    }
}
