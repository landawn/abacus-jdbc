package com.landawn.abacus.jdbc;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import org.junit.jupiter.api.Test;

import com.landawn.abacus.TestBase;

/**
 * The bounded host name is stored in the lock table and matched after a restart to remove this host's dead locks, so its
 * spelling must not change between releases.
 */
class DBLockHostNameTest extends TestBase {

    @Test
    void hostNamesThatFitTheColumnAreKept() {
        final String longest = "h".repeat(64);

        assertNull(DBLock.boundHostName(null));
        assertSame(longest, DBLock.boundHostName(longest));
    }

    @Test
    void longerHostNamesEndWithAStableHash() {
        assertEquals("h".repeat(47) + "-17c0dab46c66cd1a", DBLock.boundHostName("h".repeat(100)));
    }

    @Test
    void theKeptPrefixNeverEndsInsideASurrogatePair() {
        assertEquals("h".repeat(46) + "-f617fa768fe1e3d1", DBLock.boundHostName("h".repeat(46) + "\uD83D\uDE00" + "h".repeat(40)));
    }
}
